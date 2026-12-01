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
import com.thehub.reader.source.CbzComicPageSource
import com.thehub.reader.source.DemoSampleComicSource
import com.thehub.reader.ui.ComicReaderScreen
import com.thehub.reader.viewmodel.ReaderViewModel
import com.thehub.reader.vision.ComicObjectDetector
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

private const val MODEL_ASSET = "comic_detector.tflite"

/**
 * Usa el modelo TFLite si está en assets/ y cumple el contrato; si no, vuelve al detector
 * heurístico y lo deja asentado en logcat (tag "TheHub") para no esconder el motivo.
 */
private fun buildDetector(appContext: Context): ComicObjectDetector =
    try {
        TfliteComicObjectDetector.fromAsset(appContext, MODEL_ASSET)
    } catch (e: Exception) {
        Log.w("TheHub", "Sin modelo TFLite ($MODEL_ASSET): ${e.message}. Uso detector heurístico.")
        HeuristicComicObjectDetector()
    }
