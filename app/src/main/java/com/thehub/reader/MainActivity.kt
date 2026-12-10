package com.thehub.reader

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.thehub.reader.library.ComicLibraryRepository
import com.thehub.reader.model.AppScreen
import com.thehub.reader.model.ReadingDirection
import com.thehub.reader.prefs.ReaderPreferences
import com.thehub.reader.source.CbzComicPageSource
import com.thehub.reader.source.DemoSampleComicSource
import com.thehub.reader.ui.ComicReaderScreen
import com.thehub.reader.ui.LibraryHubScreen
import com.thehub.reader.ui.theme.LaTienditaTheme
import com.thehub.reader.viewmodel.ReaderViewModel
import com.thehub.reader.vision.CachedPageVisionAnalyzer
import com.thehub.reader.vision.ComicVisualProfile
import com.thehub.reader.vision.ComicObjectDetector
import com.thehub.reader.vision.EnsembleComicObjectDetector
import com.thehub.reader.vision.HeuristicComicObjectDetector
import com.thehub.reader.vision.LocalPageVisionAnalyzer
import com.thehub.reader.vision.MlKitBubbleOcrEngine
import com.thehub.reader.vision.TfliteComicObjectDetector
import com.thehub.reader.vision.VisionDiskCache
import com.thehub.reader.vision.YoloV4BubbleDetector
import java.io.File
import java.util.Date

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        installCrashRecorder()
        val crashFile = File(filesDir, CRASH_FILE_NAME)

        setContent {
            val context = LocalContext.current
            val appContext = context.applicationContext

            val viewModel: ReaderViewModel = viewModel(
                factory = viewModelFactory {
                    initializer {
                        val prefs = ReaderPreferences(appContext)
                        val diskCache = VisionDiskCache(appContext)
                        val detectorBundle = buildDetectorBundle(appContext)

                        var activeFingerprint = "demo_la_tiendita_v1"
                        var activeDirection = ReadingDirection.LTR
                        var activeVisualProfile = ComicVisualProfile.DEFAULT

                        val decoratedAnalyzer = CachedPageVisionAnalyzer(
                            delegate = LocalPageVisionAnalyzer(
                                detector = detectorBundle.detector,
                                ocrEngine = MlKitBubbleOcrEngine(),
                                isRtlProvider = { activeDirection == ReadingDirection.RTL },
                                visualProfileProvider = { activeVisualProfile }
                            ),
                            diskCache = diskCache,
                            fingerprintProvider = { "${activeFingerprint}__${activeVisualProfile.cacheTag}" },
                            detectorSignature = detectorBundle.signature + "+refiner5",
                            directionProvider = { activeDirection }
                        )

                        ReaderViewModel(
                            initialSource = DemoSampleComicSource(),
                            prefs = prefs,
                            libraryRepo = ComicLibraryRepository(appContext),
                            visionDiskCache = diskCache,
                            appContext = appContext,
                            visionAnalyzer = decoratedAnalyzer,
                            onSourceChanged = { newFingerprint ->
                                activeFingerprint = newFingerprint
                            },
                            onDirectionChanged = { newDir ->
                                activeDirection = newDir
                                detectorBundle.ensemble?.activeDirection = newDir
                            },
                            onVisualProfileChanged = { newProfile ->
                                activeVisualProfile = newProfile
                                detectorBundle.ensemble?.activeVisualProfile = newProfile
                            }
                        )
                    }
                }
            )

            val cbzPickerLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocument()
            ) { uri: Uri? ->
                if (uri != null) {
                    runCatching {
                        context.contentResolver.takePersistableUriPermission(
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                    }
                    val fileName = resolveDisplayName(context, uri) ?: "Cómic Local"
                    viewModel.openComic(uriString = uri.toString()) { onProgress ->
                        CbzComicPageSource.open(appContext, uri, fileName, onProgress)
                    }
                }
            }

            val state by viewModel.uiState.collectAsState()

            // Si la sesión anterior terminó en un cierre inesperado, se muestra la causa (primeras líneas).
            LaunchedEffect(Unit) {
                val report = runCatching { if (crashFile.exists()) crashFile.readText() else null }.getOrNull()
                runCatching { crashFile.delete() }
                if (!report.isNullOrBlank()) {
                    val brief = report.lineSequence().drop(2).filter { it.isNotBlank() }.take(4).joinToString("\n")
                    viewModel.onStartupNotice("La sesión anterior se cerró de forma inesperada:\n$brief")
                }
            }

            // Ante presión de memoria del sistema se sueltan cachés en vez de esperar a que lmkd mate la app.
            DisposableEffect(context) {
                val callbacks = object : ComponentCallbacks2 {
                    override fun onTrimMemory(level: Int) {
                        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
                            viewModel.trimMemory(aggressive = level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
                        }
                    }
                    override fun onConfigurationChanged(newConfig: Configuration) = Unit
                    @Deprecated("Reemplazado por onTrimMemory")
                    override fun onLowMemory() {
                        viewModel.trimMemory(aggressive = true)
                    }
                }
                appContext.registerComponentCallbacks(callbacks)
                onDispose { appContext.unregisterComponentCallbacks(callbacks) }
            }

            LaTienditaTheme {
                Crossfade(targetState = state.activeScreen, label = "rootScreen") { screen ->
                    when (screen) {
                        AppScreen.LIBRARY -> {
                            LibraryHubScreen(
                                state = state,
                                onImportComicClick = { cbzPickerLauncher.launch(arrayOf("*/*")) },
                                onOpenDemoClick = { viewModel.openDemoComic(DemoSampleComicSource()) },
                                onOpenLibraryEntry = { entry ->
                                    val uri = Uri.parse(entry.uriString)
                                    viewModel.openComic(uriString = entry.uriString) { onProgress ->
                                        CbzComicPageSource.open(appContext, uri, entry.title, onProgress)
                                    }
                                },
                                onRemoveLibraryEntry = viewModel::onRemoveLibraryEntry,
                                onDismissError = viewModel::onDismissError
                            )
                        }

                        AppScreen.READER -> {
                            ComicReaderScreen(
                                state = state,
                                onBackToLibrary = viewModel::onBackToLibrary,
                                onAdvanceStep = viewModel::onAdvanceStep,
                                onPreviousStep = viewModel::onPreviousStep,
                                onNextPage = viewModel::onNextPage,
                                onPreviousPage = viewModel::onPreviousPage,
                                onPeekFullPageChange = viewModel::onSetPeekingFullPage,
                                onTogglePeekFullPage = viewModel::onTogglePeekFullPage,
                                onToggleHud = viewModel::onToggleHud,
                                onSetHudVisible = viewModel::onSetHudVisible,
                                onToggleDirection = viewModel::onToggleDirection,
                                onCycleViewMode = viewModel::onCycleViewMode,
                                onSetViewMode = viewModel::onSetViewMode,
                                onToggleAutoPlay = viewModel::onToggleAutoPlay,
                                onStopAutoPlay = viewModel::onStopAutoPlay,
                                onCycleAutoPlaySpeed = viewModel::onCycleAutoPlaySpeed,
                                onToggleDebugOverlay = viewModel::onToggleDebugOverlay,
                                onJumpToPage = viewModel::onJumpToPage,
                                onScrubberPreview = viewModel::onScrubberPreview,
                                onUpdateSettings = viewModel::onUpdateSettings,
                                onDismissGestureHint = viewModel::onDismissGestureHint,
                                onDismissError = viewModel::onDismissError,
                                onPinchPause = viewModel::onPinchPause,
                                onResumeFromPinch = viewModel::onResumeFromPinch,
                                onAutoPlayTick = viewModel::onAutoPlayTick,
                                onRequestHighResRegion = viewModel::onRequestHighResRegion,
                                onWebtoonVisiblePageChanged = viewModel::onWebtoonVisiblePageChanged,
                                onLoadWebtoonPage = viewModel::loadWebtoonPageBitmap,
                                onPrefetchWebtoonWindow = viewModel::prefetchWebtoonWindow,
                                getCachedPageAspectRatio = viewModel::cachedPageAspectRatio
                            )
                        }
                    }
                }
            }
        }
    }
}

private const val PANEL_MODEL_ASSET = "panel_detector.tflite"
private const val MANGA_PANEL_MODEL_ASSET = "manga-panel-detector-yolo26n.tflite"
private const val BUBBLE_MODEL_ASSET = "bubble_detector.tflite"
private const val BUBBLE_V2_MODEL_ASSET = "bubble_detector_v2.tflite"
private const val SEENEva_BUBBLE_MODEL_ASSET = "yolo_seeneva.tflite"
private const val LOG_TAG = "TheHub"
private const val CRASH_FILE_NAME = "last_crash.txt"

/** Guarda la traza de cualquier excepción no capturada y deja que Android cierre la app como siempre. */
private fun MainActivity.installCrashRecorder() {
    val previous = Thread.getDefaultUncaughtExceptionHandler()
    val target = File(filesDir, CRASH_FILE_NAME)
    Thread.setDefaultUncaughtExceptionHandler { thread, error ->
        runCatching {
            target.writeText("${Date()}\n${thread.name}\n${Log.getStackTraceString(error)}".take(6000))
        }
        previous?.uncaughtException(thread, error)
    }
}

private data class DetectorBundle(
    val detector: ComicObjectDetector,
    val ensemble: EnsembleComicObjectDetector?,
    val signature: String
)

private fun buildDetectorBundle(appContext: Context): DetectorBundle {
    val entries = mutableListOf<EnsembleComicObjectDetector.ModelEntry>()
    val activeIds = mutableListOf<String>()

    // 1) Detectores de viñetas (occidental + especialista en manga)
    loadYoloDetectorIfAvailable(appContext, PANEL_MODEL_ASSET, listOf("panel"))?.let { model ->
        entries.add(
            EnsembleComicObjectDetector.ModelEntry(
                id = "panel_v1",
                detector = model,
                allowedLabels = setOf("panel"),
                ltrWeight = 1.25f,
                rtlWeight = 0.95f
            )
        )
        activeIds.add("panel_v1")
    }
    loadYoloDetectorIfAvailable(appContext, MANGA_PANEL_MODEL_ASSET, listOf("panel", "bubble"))?.let { model ->
        entries.add(
            EnsembleComicObjectDetector.ModelEntry(
                id = "manga_panel_yolo26n",
                detector = model,
                allowedLabels = setOf("panel"),
                ltrWeight = 0.90f,
                rtlWeight = 1.35f
            )
        )
        activeIds.add("manga_panel_yolo26n")
    }

    // 2) Detectores de globos (YOLO general + YOLOv4 Seeneva)
    loadYoloDetectorIfAvailable(appContext, BUBBLE_MODEL_ASSET, listOf("bubble"))?.let { model ->
        entries.add(
            EnsembleComicObjectDetector.ModelEntry(
                id = "bubble_v1",
                detector = model,
                allowedLabels = setOf("bubble"),
                ltrWeight = 1.15f,
                rtlWeight = 1.05f
            )
        )
        activeIds.add("bubble_v1")
    }
    loadYoloDetectorIfAvailable(appContext, BUBBLE_V2_MODEL_ASSET, listOf("bubble"))?.let { model ->
        entries.add(
            EnsembleComicObjectDetector.ModelEntry(
                id = "bubble_v2",
                detector = model,
                allowedLabels = setOf("bubble"),
                ltrWeight = 1.20f,
                rtlWeight = 1.15f
            )
        )
        activeIds.add("bubble_v2")
    }
    loadYoloV4BubbleDetectorIfAvailable(appContext, SEENEva_BUBBLE_MODEL_ASSET)?.let { model ->
        entries.add(
            EnsembleComicObjectDetector.ModelEntry(
                id = "yolo_seeneva",
                detector = model,
                allowedLabels = setOf("bubble"),
                ltrWeight = 1.00f,
                rtlWeight = 1.25f
            )
        )
        activeIds.add("yolo_seeneva")
    }

    val hasPanelModel = entries.any { "panel" in it.allowedLabels }
    val hasBubbleModel = entries.any { "bubble" in it.allowedLabels }

    if (!hasPanelModel || !hasBubbleModel) {
        val heuristic = HeuristicComicObjectDetector()
        val missingLabels = buildSet {
            if (!hasPanelModel) add("panel")
            if (!hasBubbleModel) add("bubble")
        }
        entries.add(
            EnsembleComicObjectDetector.ModelEntry(
                id = "heuristic",
                detector = heuristic,
                allowedLabels = missingLabels,
                ltrWeight = 1.0f,
                rtlWeight = 1.0f
            )
        )
        activeIds.add("heuristic")
    }

    val signature = activeIds.joinToString("+").ifEmpty { "heuristic" }
    Log.i(LOG_TAG, "Ensemble activo [$signature] (${entries.size} detectores)")

    if (entries.size == 1) {
        return DetectorBundle(
            detector = entries.first().detector,
            ensemble = null,
            signature = signature
        )
    }

    val ensemble = EnsembleComicObjectDetector(entries = entries)
    return DetectorBundle(
        detector = ensemble,
        ensemble = ensemble,
        signature = signature
    )
}

private fun loadYoloDetectorIfAvailable(
    appContext: Context,
    assetName: String,
    labels: List<String>
): ComicObjectDetector? {
    if (!appContext.hasAsset(assetName)) {
        Log.i(LOG_TAG, "Modelo opcional $assetName no presente en assets/")
        return null
    }
    return try {
        TfliteComicObjectDetector.fromAsset(appContext, assetName, labels = labels)
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Error cargando $assetName: ${e.message}")
        null
    }
}

private fun loadYoloV4BubbleDetectorIfAvailable(
    appContext: Context,
    assetName: String
): ComicObjectDetector? {
    if (!appContext.hasAsset(assetName)) {
        Log.i(LOG_TAG, "Modelo opcional $assetName no presente en assets/")
        return null
    }
    return try {
        YoloV4BubbleDetector.fromAsset(appContext, assetName, labels = listOf("bubble"))
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Error cargando YOLOv4 $assetName: ${e.message}")
        null
    }
}

private fun Context.hasAsset(fileName: String): Boolean =
    try {
        assets.open(fileName).close()
        true
    } catch (_: Exception) {
        false
    }

private fun resolveDisplayName(context: Context, uri: Uri): String? {
    runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) {
                    val name = cursor.getString(idx)
                    if (!name.isNullOrBlank()) return name
                }
            }
        }
    }
    return DocumentFile.fromSingleUri(context, uri)?.name
        ?: uri.lastPathSegment?.substringAfterLast('/')
}
