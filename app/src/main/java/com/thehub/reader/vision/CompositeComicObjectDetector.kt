package com.thehub.reader.vision

import android.graphics.Bitmap
import java.io.Closeable

/**
 * Combina dos detectores: viñetas de uno y globos del otro.
 *
 * Caso típico: un modelo TFLite de UNA sola clase ("bubble") + el detector heurístico (o un
 * segundo modelo "panel") para las viñetas. Cada detector se filtra por etiqueta, así que el
 * heurístico ya no puede inyectar globos falsos cuando hay un modelo de globos.
 */
class CompositeComicObjectDetector(
    private val panelDetector: ComicObjectDetector,
    private val bubbleDetector: ComicObjectDetector
) : ComicObjectDetector, Closeable {

    override fun close() {
        val unique = listOf(panelDetector, bubbleDetector).distinct()
        unique.forEach { (it as? Closeable)?.close() }
    }

    override suspend fun detectObjects(bitmap: Bitmap): List<RawObjectDetection> {
        val panels = panelDetector.detectObjects(bitmap)
            .filter { it.label.equals("panel", ignoreCase = true) }
        val bubbles = bubbleDetector.detectObjects(bitmap)
            .filter { it.label.equals("bubble", ignoreCase = true) }
        return panels + bubbles
    }
}
