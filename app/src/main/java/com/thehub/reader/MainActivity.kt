package com.thehub.reader

import android.content.Context
import android.content.Intent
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.thehub.reader.library.ComicLibraryRepository
import com.thehub.reader.model.AppScreen
import com.thehub.reader.prefs.ReaderPreferences
import com.thehub.reader.source.CbzComicPageSource
import com.thehub.reader.source.DemoSampleComicSource
import com.thehub.reader.ui.ComicReaderScreen
import com.thehub.reader.ui.LibraryHubScreen
import com.thehub.reader.ui.theme.LaTienditaTheme
import com.thehub.reader.viewmodel.ReaderViewModel
import com.thehub.reader.vision.ComicObjectDetector
import com.thehub.reader.vision.CompositeComicObjectDetector
import com.thehub.reader.vision.HeuristicComicObjectDetector
import com.thehub.reader.vision.LocalPageVisionAnalyzer
import com.thehub.reader.vision.MlKitBubbleOcrEngine
import com.thehub.reader.vision.TfliteComicObjectDetector
import com.thehub.reader.vision.VisionDiskCache

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)

        setContent {
            val context = LocalContext.current
            val appContext = context.applicationContext

            val viewModel: ReaderViewModel = viewModel(
                factory = viewModelFactory {
                    initializer {
                        ReaderViewModel(
                            initialSource = DemoSampleComicSource(),
                            prefs = ReaderPreferences(appContext),
                            libraryRepo = ComicLibraryRepository(appContext),
                            visionDiskCache = VisionDiskCache(appContext),
                            appContext = appContext,
                            visionAnalyzer = LocalPageVisionAnalyzer(
                                detector = buildDetector(appContext),
                                ocrEngine = MlKitBubbleOcrEngine()
                            )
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
                                onToggleAutoPlay = viewModel::onToggleAutoPlay,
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
                                onRequestHighResRegion = viewModel::onRequestHighResRegion
                            )
                        }
                    }
                }
            }
        }
    }
}

private const val PANEL_MODEL_ASSET = "panel_detector.tflite"
private const val BUBBLE_MODEL_ASSET = "bubble_detector.tflite"
private const val LOG_TAG = "TheHub"

private fun buildDetector(appContext: Context): ComicObjectDetector {
    val panelModel = loadTfliteDetectorIfAvailable(appContext, PANEL_MODEL_ASSET, "panel")
    val bubbleModel = loadTfliteDetectorIfAvailable(appContext, BUBBLE_MODEL_ASSET, "bubble")
    val heuristic = HeuristicComicObjectDetector()

    Log.i(
        LOG_TAG,
        "Detector: viñetas=${if (panelModel != null) "TFLite" else "heurístico"}, " +
            "globos=${if (bubbleModel != null) "TFLite" else "heurístico"}"
    )
    if (panelModel == null && bubbleModel == null) return heuristic

    return CompositeComicObjectDetector(
        panelDetector = panelModel ?: heuristic,
        bubbleDetector = bubbleModel ?: heuristic
    )
}

private fun loadTfliteDetectorIfAvailable(
    appContext: Context,
    assetName: String,
    label: String
): ComicObjectDetector? {
    if (!appContext.hasAsset(assetName)) {
        Log.w(LOG_TAG, "No está $assetName en assets/")
        return null
    }
    return try {
        TfliteComicObjectDetector.fromAsset(appContext, assetName, labels = listOf(label))
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Error cargando $assetName: ${e.message}")
        null
    }
}

private fun Context.hasAsset(fileName: String): Boolean =
    try {
        assets.open(fileName).close()
        true
    } catch (e: Exception) {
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
