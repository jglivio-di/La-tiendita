package com.thehub.reader

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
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
import com.thehub.reader.source.CbzComicPageSource
import com.thehub.reader.source.DemoSampleComicSource
import com.thehub.reader.ui.ComicReaderScreen
import com.thehub.reader.viewmodel.ReaderViewModel
import com.thehub.reader.vision.ComicObjectDetector
import com.thehub.reader.vision.HeuristicComicObjectDetector
import com.thehub.reader.vision.LocalPageVisionAnalyzer
import com.thehub.reader.vision.MlKitBubbleOcrEngine
import com.thehub.reader.vision.TfliteComicObjectDetector
import java.io.Closeable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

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
                    val fileName = DocumentFile.fromSingleUri(context, uri)?.name ?: "Cómic Local.cbz"
                    // appContext: el ViewModel no debe retener la Activity.
                    // La apertura (copia + índice del zip) corre en IO dentro del ViewModel.
                    viewModel.openComic { CbzComicPageSource.open(appContext, uri, fileName) }
                }
            }

            MaterialTheme(colorScheme = darkColorScheme()) {
                ComicReaderScreen(
                    viewModel = viewModel,
                    onOpenCbzClick = {
                        cbzPickerLauncher.launch(
                            arrayOf(
                                "application/vnd.comicbook+zip",
                                "application/zip",
                                "application/x-cbz",
                                "*/*"
                            )
                        )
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
 * Arma el detector de objetos del cómic según qué modelos existan en assets/:
 * - Intenta cargar `panel_detector.tflite` y `bubble_detector.tflite` por separado.
 * - Si falta alguno (o falla su carga), mantiene `HeuristicComicObjectDetector()` como respaldo.
 * - Si hay más de un detector activo, los combina en paralelo con `CompositeComicObjectDetector`.
 */
private fun buildDetector(appContext: Context): ComicObjectDetector {
    val activeDetectors = mutableListOf<ComicObjectDetector>()

    val panelDetector = loadTfliteDetectorIfAvailable(
        appContext = appContext,
        assetName = PANEL_MODEL_ASSET,
        labels = listOf("panel")
    )
    if (panelDetector != null) {
        activeDetectors += panelDetector
    } else {
        Log.w(LOG_TAG, "Sin modelo TFLite ($PANEL_MODEL_ASSET): se usará respaldo heurístico para viñetas.")
    }

    val bubbleDetector = loadTfliteDetectorIfAvailable(
        appContext = appContext,
        assetName = BUBBLE_MODEL_ASSET,
        labels = listOf("bubble")
    )
    if (bubbleDetector != null) {
        activeDetectors += bubbleDetector
    } else {
        Log.w(LOG_TAG, "Sin modelo TFLite ($BUBBLE_MODEL_ASSET): se usará respaldo heurístico para globos.")
    }

    // Mientras no estén ambos modelos especializados, agregamos el detector heurístico
    // como respaldo para cubrir lo que falte.
    if (activeDetectors.size < 2) {
        activeDetectors += HeuristicComicObjectDetector()
    }

    return when (activeDetectors.size) {
        0 -> HeuristicComicObjectDetector()
        1 -> activeDetectors.first()
        else -> CompositeComicObjectDetector(activeDetectors)
    }
}

private fun loadTfliteDetectorIfAvailable(
    appContext: Context,
    assetName: String,
    labels: List<String>
): ComicObjectDetector? {
    if (!appContext.hasAsset(assetName)) return null

    return try {
        TfliteComicObjectDetector.fromAsset(appContext, assetName, labels)
    } catch (_: NoSuchMethodError) {
        try {
            TfliteComicObjectDetector.fromAsset(appContext, assetName)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Error cargando $assetName: ${e.message}")
            null
        }
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Error cargando $assetName: ${e.message}")
        null
    }
}

private fun Context.hasAsset(fileName: String): Boolean {
    return try {
        assets.open(fileName).close()
        true
    } catch (_: Exception) {
        false
    }
}

private class CompositeComicObjectDetector(
    private val detectors: List<ComicObjectDetector>
) : ComicObjectDetector, Closeable {

    override suspend fun detectObjects(bitmap: Bitmap) =
        coroutineScope {
            detectors
                .map { detector -> async { detector.detectObjects(bitmap) } }
                .awaitAll()
                .flatten()
        }

    override fun close() {
        detectors.forEach { detector ->
            runCatching {
                when (detector) {
                    is Closeable -> detector.close()
                    is AutoCloseable -> detector.close()
                }
            }
        }
    }
}
