package com.thehub.reader

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.platform.LocalContext
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.thehub.reader.cache.AnalysisCache
import com.thehub.reader.prefs.ReaderPreferences
import java.io.File
import com.thehub.reader.source.CbzComicPageSource
import com.thehub.reader.source.DemoSampleComicSource
import com.thehub.reader.ui.ComicReaderScreen
import com.thehub.reader.viewmodel.ReaderViewModel
import com.thehub.reader.vision.ComicObjectDetector
import com.thehub.reader.vision.CompositeComicObjectDetector
import com.thehub.reader.vision.HeuristicComicObjectDetector
import com.thehub.reader.vision.LocalPageVisionAnalyzer
import com.thehub.reader.vision.MlKitBubbleOcrEngine
import com.thehub.reader.vision.TfliteComicObjectDetector

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            val context = LocalContext.current
            val appContext = context.applicationContext
            // FIX: el ViewModel ahora vive en el ViewModelStore (sobrevive a la rotación
            // y se limpia solo en onCleared), en vez de un remember{} que se perdía.
            val viewModel: ReaderViewModel = viewModel(
                factory = viewModelFactory {
                    initializer {
                        ReaderViewModel(
                            initialSource = DemoSampleComicSource(),
                            prefs = ReaderPreferences(appContext),
                            analysisCache = AnalysisCache(File(appContext.cacheDir, "analysis")),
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
                    // appContext: el ViewModel no debe retener la Activity.
                    // La apertura (copia + índice del archivo) corre en IO dentro del ViewModel.
                    viewModel.openComic { CbzComicPageSource.open(appContext, uri, fileName) }
                }
            }

            MaterialTheme(colorScheme = darkColorScheme()) {
                ComicReaderScreen(
                    viewModel = viewModel,
                    onOpenCbzClick = {
                        cbzPickerLauncher.launch(arrayOf("*/*"))
                    },
                    onLoadDemoClick = {
                        viewModel.setComicSource(DemoSampleComicSource())
                    }
                )
            }
        }
    }
}

private const val PANEL_MODEL_ASSET = "panel_detector.tflite"
private const val BUBBLE_MODEL_ASSET = "bubble_detector.tflite"
private const val LOG_TAG = "TheHub"

/**
 * Viñetas: panel_detector.tflite; globos: bubble_detector.tflite (ambos de 1 clase).
 * Lo que falte lo cubre el detector heurístico, pero SOLO para esa etiqueta: así nunca
 * aparecen globos duplicados o falsos del heurístico cuando ya hay modelo de globos.
 */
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
