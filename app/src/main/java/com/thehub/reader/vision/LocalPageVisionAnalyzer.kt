package com.thehub.reader.vision

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import com.thehub.reader.model.DetectedBubble
import com.thehub.reader.model.DetectedPanel
import com.thehub.reader.model.RawPoint
import com.thehub.reader.viewmodel.PageVisionAnalyzer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

data class RawObjectDetection(
    val label: String,
    val confidence: Float,
    val normalizedBox: Rect
)

interface ComicObjectDetector {
    suspend fun detectObjects(bitmap: Bitmap): List<RawObjectDetection>
}

interface BubbleOcrEngine {
    suspend fun recognizeText(croppedBubble: Bitmap): String?
}

class LocalPageVisionAnalyzer(
    private val detector: ComicObjectDetector,
    private val ocrEngine: BubbleOcrEngine? = null,
    private val minPanelConfidence: Float = 0.45f,
    private val minBubbleConfidence: Float = 0.40f
) : PageVisionAnalyzer {

    override suspend fun analyzePage(
        pageIndex: Int,
        bitmap: ImageBitmap
    ): Pair<List<DetectedPanel>, List<DetectedBubble>> {
        val androidBitmap = bitmap.asAndroidBitmap()
        val rawDetections = detector.detectObjects(androidBitmap)

        val panels = rawDetections
            .filter { it.label.equals("panel", ignoreCase = true) && it.confidence >= minPanelConfidence }
            .mapIndexed { idx, det ->
                val clamped = det.normalizedBox.clampUnit()
                DetectedPanel(
                    id = idx + 1,
                    bounds = clamped,
                    polygon = clamped.toQuadPolygon()
                )
            }

        // Orden correcto: detectar -> contorno -> separar globos pegados -> OCR sobre cada globo FINAL.
        // (Antes el split ocurría después del OCR en el Sorter y se perdía el texto y los ids chocaban.)
        val detectedBubbles = rawDetections
            .filter { it.label.equals("bubble", ignoreCase = true) && it.confidence >= minBubbleConfidence }
            .mapIndexed { idx, det ->
                val clamped = det.normalizedBox.clampUnit()
                DetectedBubble(
                    id = idx + 1,
                    bounds = clamped,
                    polygon = BubbleContourExtractor.extractOrganicContour(
                        bitmap = androidBitmap,
                        normalizedBox = clamped
                    ),
                    ocrText = null
                )
            }

        val splitBubbles = detectedBubbles
            .flatMap { BubbleSplitter.splitIfMerged(it) }
            .mapIndexed { idx, bubble -> bubble.copy(id = idx + 1) }

        val bubbles = if (ocrEngine == null) {
            splitBubbles
        } else {
            coroutineScope {
                splitBubbles
                    .map { bubble ->
                        async { bubble.copy(ocrText = extractBubbleText(androidBitmap, bubble.bounds)) }
                    }
                    .awaitAll()
            }
        }

        return panels to bubbles
    }

    private suspend fun extractBubbleText(
        bitmap: Bitmap,
        normalizedBox: Rect
    ): String? {
        val engine = ocrEngine ?: return null
        val left = (normalizedBox.left * bitmap.width).toInt().coerceIn(0, bitmap.width - 1)
        val top = (normalizedBox.top * bitmap.height).toInt().coerceIn(0, bitmap.height - 1)
        val width = (normalizedBox.width * bitmap.width).toInt().coerceIn(1, bitmap.width - left)
        val height = (normalizedBox.height * bitmap.height).toInt().coerceIn(1, bitmap.height - top)

        if (width < 8 || height < 8) return null

        val crop = Bitmap.createBitmap(bitmap, left, top, width, height)
        return try {
            engine.recognizeText(crop)?.trim()?.takeIf { it.isNotEmpty() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null // un OCR fallido no debe impedir mostrar la página
        } finally {
            // createBitmap puede devolver el MISMO bitmap si el recorte es la imagen completa.
            if (crop !== bitmap) crop.recycle()
        }
    }

    private fun Rect.clampUnit(): Rect = Rect(
        left = left.coerceIn(0f, 1f),
        top = top.coerceIn(0f, 1f),
        right = right.coerceIn(0f, 1f),
        bottom = bottom.coerceIn(0f, 1f)
    )

    private fun Rect.toQuadPolygon(): List<RawPoint> = listOf(
        RawPoint(left, top),
        RawPoint(right, top),
        RawPoint(right, bottom),
        RawPoint(left, bottom)
    )
}

object BubbleContourExtractor {

    fun extractOrganicContour(
        bitmap: Bitmap,
        normalizedBox: Rect,
        rayCount: Int = 24
    ): List<RawPoint> {
        val boxLeft = (normalizedBox.left * bitmap.width).toInt().coerceIn(0, bitmap.width - 1)
        val boxTop = (normalizedBox.top * bitmap.height).toInt().coerceIn(0, bitmap.height - 1)
        val boxRight = (normalizedBox.right * bitmap.width).toInt().coerceIn(boxLeft + 1, bitmap.width)
        val boxBottom = (normalizedBox.bottom * bitmap.height).toInt().coerceIn(boxTop + 1, bitmap.height)

        val w = boxRight - boxLeft
        val h = boxBottom - boxTop
        if (w < 12 || h < 12) return normalizedBox.toFallbackEllipse(rayCount)

        val cx = boxLeft + w / 2f
        val cy = boxTop + h / 2f
        val rx = w / 2f
        val ry = h / 2f

        val interiorLuma = sampleCenterLuma(bitmap, cx.toInt(), cy.toInt(), rx, ry)
        val points = mutableListOf<RawPoint>()

        for (i in 0 until rayCount) {
            val angle = (2.0 * PI * i) / rayCount
            val cosA = cos(angle).toFloat()
            val sinA = sin(angle).toFloat()

            var hitT = 0.92f
            val steps = 16
            for (s in steps downTo 4) {
                val t = s.toFloat() / steps.toFloat()
                val px = (cx + cosA * rx * t).toInt().coerceIn(boxLeft, boxRight - 1)
                val py = (cy + sinA * ry * t).toInt().coerceIn(boxTop, boxBottom - 1)
                val luma = pixelLuma(bitmap.getPixel(px, py))

                val isBorderStroke = luma < 75f && interiorLuma > 165f
                val isInsideBubble = kotlin.math.abs(luma - interiorLuma) < 42f

                if (isBorderStroke || isInsideBubble) {
                    hitT = (t + 0.04f).coerceAtMost(1.0f)
                    break
                }
            }

            val normX = ((cx + cosA * rx * hitT) / bitmap.width.toFloat()).coerceIn(0f, 1f)
            val normY = ((cy + sinA * ry * hitT) / bitmap.height.toFloat()).coerceIn(0f, 1f)
            points.add(RawPoint(normX, normY))
        }

        return smoothPolygon(points)
    }

    private fun sampleCenterLuma(
        bitmap: Bitmap,
        cx: Int,
        cy: Int,
        rx: Float,
        ry: Float
    ): Float {
        var sum = 0f
        var count = 0
        val dx = (rx * 0.25f).toInt().coerceAtLeast(1)
        val dy = (ry * 0.25f).toInt().coerceAtLeast(1)

        for (ox in -dx..dx step max(1, dx)) {
            for (oy in -dy..dy step max(1, dy)) {
                val px = (cx + ox).coerceIn(0, bitmap.width - 1)
                val py = (cy + oy).coerceIn(0, bitmap.height - 1)
                sum += pixelLuma(bitmap.getPixel(px, py))
                count++
            }
        }
        return if (count > 0) sum / count else 230f
    }

    private fun pixelLuma(color: Int): Float {
        val r = AndroidColor.red(color)
        val g = AndroidColor.green(color)
        val b = AndroidColor.blue(color)
        return 0.299f * r + 0.587f * g + 0.114f * b
    }

    private fun smoothPolygon(points: List<RawPoint>): List<RawPoint> {
        if (points.size < 5) return points
        return points.indices.map { i ->
            val prev = points[(i - 1 + points.size) % points.size]
            val curr = points[i]
            val next = points[(i + 1) % points.size]
            RawPoint(
                x = prev.x * 0.2f + curr.x * 0.6f + next.x * 0.2f,
                y = prev.y * 0.2f + curr.y * 0.6f + next.y * 0.2f
            )
        }
    }

    private fun Rect.toFallbackEllipse(segments: Int): List<RawPoint> {
        val cx = center.x
        val cy = center.y
        val rx = width / 2f
        val ry = height / 2f
        return (0 until segments).map { i ->
            val angle = (2.0 * PI * i) / segments
            RawPoint(
                x = (cx + cos(angle).toFloat() * rx).coerceIn(0f, 1f),
                y = (cy + sin(angle).toFloat() * ry).coerceIn(0f, 1f)
            )
        }
    }
}
