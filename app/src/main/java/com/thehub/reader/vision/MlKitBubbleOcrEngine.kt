package com.thehub.reader.vision

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.tasks.await
import java.io.Closeable

/**
 * OCR offline con ML Kit (modelo LATINO incluido en la app).
 *
 * Limitación importante: el reconocedor latino NO lee japonés/chino/coreano. Para manga en
 * japonés hay que cambiar a la dependencia com.google.mlkit:text-recognition-japanese y usar
 * JapaneseTextRecognizerOptions.Builder().build(). Aun así, el texto vertical rinde regular.
 */
class MlKitBubbleOcrEngine : BubbleOcrEngine, Closeable {

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    override suspend fun recognizeText(croppedBubble: Bitmap): String? {
        val result = recognizer.process(InputImage.fromBitmap(croppedBubble, 0)).await()
        return result.text.trim().takeIf { it.isNotEmpty() }
    }

    override fun close() {
        recognizer.close()
    }
}
