package com.thehub.reader.vision

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.compose.ui.geometry.Rect
import kotlin.math.max
import kotlin.math.min

/**
 * Detector heurístico listo para pruebas inmediatas en la maqueta sin necesitar aún
 * el archivo .tflite entrenado:
 * 1. Detecta viñetas buscando calles/márgenes (gutters) horizontales y verticales uniformes.
 * 2. Detecta burbujas de diálogo dentro de cada viñeta buscando regiones interiores claras
 *    con alto contraste interno (letras oscuras sobre globo claro).
 *
 * Cuando conectes el modelo TFLite real, implementás [ComicObjectDetector] y reemplazás esta clase.
 */
class HeuristicComicObjectDetector : ComicObjectDetector {

    override suspend fun detectObjects(bitmap: Bitmap): List<RawObjectDetection> {
        val scaledW = 320
        val ratio = bitmap.height.toFloat() / bitmap.width.coerceAtLeast(1)
        val scaledH = (scaledW * ratio).toInt().coerceIn(64, 640)
        val small = Bitmap.createScaledBitmap(bitmap, scaledW, scaledH, true)

        return try {
            val panels = detectPanelsByGutters(small)
            val results = mutableListOf<RawObjectDetection>()

            panels.forEach { panelRect ->
                results.add(
                    RawObjectDetection(
                        label = "panel",
                        confidence = 0.85f,
                        normalizedBox = panelRect
                    )
                )
                val bubbles = detectBubblesInsidePanel(small, panelRect)
                bubbles.forEach { bubbleRect ->
                    results.add(
                        RawObjectDetection(
                            label = "bubble",
                            confidence = 0.78f,
                            normalizedBox = bubbleRect
                        )
                    )
                }
            }
            results
        } finally {
            if (small !== bitmap) small.recycle()
        }
    }

    private fun detectPanelsByGutters(bmp: Bitmap): List<Rect> {
        val w = bmp.width
        val h = bmp.height
        val bgLuma = estimateBorderLuma(bmp)

        // Detectar bandas horizontales (filas de viñetas)
        val rowIsGutter = BooleanArray(h) { y ->
            var uniformCount = 0
            for (x in 0 until w step 2) {
                val luma = lumaAt(bmp, x, y)
                if (kotlin.math.abs(luma - bgLuma) < 28f) uniformCount++
            }
            uniformCount.toFloat() / (w / 2f) > 0.86f
        }

        val yIntervals = extractContentIntervals(rowIsGutter, minSpan = (h * 0.08f).toInt())
        if (yIntervals.isEmpty()) {
            return listOf(Rect(0.02f, 0.02f, 0.98f, 0.98f))
        }

        val panels = mutableListOf<Rect>()
        for ((yStart, yEnd) in yIntervals) {
            val colIsGutter = BooleanArray(w) { x ->
                var uniformCount = 0
                val spanH = (yEnd - yStart).coerceAtLeast(1)
                for (y in yStart until yEnd step 2) {
                    val luma = lumaAt(bmp, x, y)
                    if (kotlin.math.abs(luma - bgLuma) < 28f) uniformCount++
                }
                uniformCount.toFloat() / (spanH / 2f).coerceAtLeast(1f) > 0.86f
            }

            val xIntervals = extractContentIntervals(colIsGutter, minSpan = (w * 0.10f).toInt())
            if (xIntervals.isEmpty()) {
                panels.add(
                    Rect(
                        left = 0.02f,
                        top = yStart.toFloat() / h,
                        right = 0.98f,
                        bottom = yEnd.toFloat() / h
                    )
                )
            } else {
                for ((xStart, xEnd) in xIntervals) {
                    panels.add(
                        Rect(
                            left = xStart.toFloat() / w,
                            top = yStart.toFloat() / h,
                            right = xEnd.toFloat() / w,
                            bottom = yEnd.toFloat() / h
                        )
                    )
                }
            }
        }
        return panels
    }

    private fun detectBubblesInsidePanel(bmp: Bitmap, panel: Rect): List<Rect> {
        val w = bmp.width
        val h = bmp.height
        val pLeft = (panel.left * w).toInt().coerceIn(0, w - 1)
        val pTop = (panel.top * h).toInt().coerceIn(0, h - 1)
        val pRight = (panel.right * w).toInt().coerceIn(pLeft + 1, w)
        val pBottom = (panel.bottom * h).toInt().coerceIn(pTop + 1, h)

        val cellSize = 6
        val cols = ((pRight - pLeft) / cellSize).coerceAtLeast(1)
        val rows = ((pBottom - pTop) / cellSize).coerceAtLeast(1)
        val candidate = Array(rows) { BooleanArray(cols) }

        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val cx = pLeft + c * cellSize + cellSize / 2
                val cy = pTop + r * cellSize + cellSize / 2
                if (cx < pRight && cy < pBottom) {
                    val luma = lumaAt(bmp, cx, cy)
                    candidate[r][c] = luma > 212f
                }
            }
        }

        val visited = Array(rows) { BooleanArray(cols) }
        val bubbles = mutableListOf<Rect>()

        for (r in 0 until rows) {
            for (c in 0 until cols) {
                if (candidate[r][c] && !visited[r][c]) {
                    var minR = r
                    var maxR = r
                    var minC = c
                    var maxC = c
                    var count = 0
                    val queue = ArrayDeque<Pair<Int, Int>>()
                    queue.add(r to c)
                    visited[r][c] = true

                    while (queue.isNotEmpty()) {
                        val (cr, cc) = queue.removeFirst()
                        count++
                        minR = min(minR, cr)
                        maxR = max(maxR, cr)
                        minC = min(minC, cc)
                        maxC = max(maxC, cc)

                        for ((dr, dc) in listOf(-1 to 0, 1 to 0, 0 to -1, 0 to 1)) {
                            val nr = cr + dr
                            val nc = cc + dc
                            if (nr in 0 until rows && nc in 0 until cols &&
                                candidate[nr][nc] && !visited[nr][nc]
                            ) {
                                visited[nr][nc] = true
                                queue.add(nr to nc)
                            }
                        }
                    }

                    val boxW = (maxC - minC + 1) * cellSize
                    val boxH = (maxR - minR + 1) * cellSize
                    val panelW = (pRight - pLeft).coerceAtLeast(1)
                    val panelH = (pBottom - pTop).coerceAtLeast(1)

                    // Filtramos motas diminutas o fondos enteros demasiado grandes
                    val areaRatio = (boxW * boxH).toFloat() / (panelW * panelH)
                    if (count >= 4 && areaRatio in 0.015f..0.42f) {
                        val left = ((pLeft + minC * cellSize - 4).coerceAtLeast(pLeft)).toFloat() / w
                        val top = ((pTop + minR * cellSize - 4).coerceAtLeast(pTop)).toFloat() / h
                        val right = ((pLeft + (maxC + 1) * cellSize + 4).coerceAtMost(pRight)).toFloat() / w
                        val bottom = ((pTop + (maxR + 1) * cellSize + 4).coerceAtMost(pBottom)).toFloat() / h
                        bubbles.add(Rect(left, top, right, bottom))
                    }
                }
            }
        }
        return bubbles
    }

    private fun extractContentIntervals(isGutter: BooleanArray, minSpan: Int): List<Pair<Int, Int>> {
        val intervals = mutableListOf<Pair<Int, Int>>()
        var start = -1
        for (i in isGutter.indices) {
            if (!isGutter[i] && start == -1) {
                start = i
            } else if (isGutter[i] && start != -1) {
                if (i - start >= minSpan) intervals.add(start to i)
                start = -1
            }
        }
        if (start != -1 && isGutter.size - start >= minSpan) {
            intervals.add(start to isGutter.size)
        }
        return intervals
    }

    private fun estimateBorderLuma(bmp: Bitmap): Float {
        var sum = 0f
        var count = 0
        for (x in 0 until bmp.width step 4) {
            sum += lumaAt(bmp, x, 1)
            sum += lumaAt(bmp, x, bmp.height - 2)
            count += 2
        }
        return if (count > 0) sum / count else 245f
    }

    private fun lumaAt(bmp: Bitmap, x: Int, y: Int): Float {
        val c = bmp.getPixel(x.coerceIn(0, bmp.width - 1), y.coerceIn(0, bmp.height - 1))
        return 0.299f * AndroidColor.red(c) + 0.587f * AndroidColor.green(c) + 0.114f * AndroidColor.blue(c)
    }
}
