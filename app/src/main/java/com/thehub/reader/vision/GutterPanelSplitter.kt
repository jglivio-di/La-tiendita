package com.thehub.reader.vision

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.geometry.Rect
import com.thehub.reader.model.DetectedPanel
import com.thehub.reader.model.RawPoint
import kotlin.math.max
import kotlin.math.min

/**
 * Agente geométrico-visual que detecta "super-cajas" (dos o más viñetas fusionadas en fila,
 * columna o bloque) buscando calles rectas reales (blancas o negras) en los píxeles de la página.
 */
object GutterPanelSplitter {

    fun splitMergedPanels(
        bitmap: Bitmap,
        panels: List<DetectedPanel>,
        visualProfile: ComicVisualProfile,
        depth: Int = 0
    ): List<DetectedPanel> {
        if (depth >= 1 || panels.isEmpty()) return panels
        val w = bitmap.width
        val h = bitmap.height
        if (w < 60 || h < 60) return panels

        val result = mutableListOf<DetectedPanel>()
        var didSplit = false

        for (panel in panels) {
            val subRects = trySplitRect(bitmap, panel.bounds, visualProfile)
            if (subRects.size > 1) {
                didSplit = true
                for (r in subRects) {
                    result.add(
                        DetectedPanel(
                            id = result.size + 1,
                            bounds = r,
                            polygon = r.toQuadPolygon()
                        )
                    )
                }
            } else {
                result.add(panel)
            }
        }

        return if (didSplit) {
            splitMergedPanels(bitmap, result, visualProfile, depth + 1)
        } else {
            result.mapIndexed { idx, p -> p.copy(id = idx + 1) }
        }
    }

    private fun trySplitRect(
        bitmap: Bitmap,
        r: Rect,
        visualProfile: ComicVisualProfile
    ): List<Rect> {
        // Primero intentar corte horizontal solo si el panel es suficientemente alto para 2 filas reales
        if (r.height >= 0.32f) {
            val hCut = findBestHorizontalGutter(bitmap, r, visualProfile)
            if (hCut != null) {
                val topRect = Rect(r.left, r.top, r.right, hCut.first)
                val botRect = Rect(r.left, hCut.second, r.right, r.bottom)
                if (topRect.height >= 0.14f && botRect.height >= 0.14f) {
                    return listOf(topRect, botRect)
                }
            }
        }

        // Luego intentar corte vertical solo si el panel es suficientemente ancho para 2 columnas reales
        if (r.width >= 0.42f) {
            val vCut = findBestVerticalGutter(bitmap, r, visualProfile)
            if (vCut != null) {
                val leftRect = Rect(r.left, r.top, vCut.first, r.bottom)
                val rightRect = Rect(vCut.second, r.top, r.right, r.bottom)
                if (leftRect.width >= 0.20f && rightRect.width >= 0.20f) {
                    return listOf(leftRect, rightRect)
                }
            }
        }

        return listOf(r)
    }

    private fun isMatchingGutterPixel(luma: Float, sat: Int, profile: ComicVisualProfile): Boolean =
        when (profile.gutterTheme) {
            GutterTheme.WHITE_GUTTER -> luma >= 224f && sat <= 24
            GutterTheme.DARK_BLEED -> (luma <= 36f && sat <= 24) || (luma >= 232f && sat <= 22)
        }

    private fun findBestVerticalGutter(
        bitmap: Bitmap,
        r: Rect,
        profile: ComicVisualProfile
    ): Pair<Float, Float>? {
        val bw = bitmap.width
        val bh = bitmap.height
        val xStart = ((r.left + r.width * 0.18f) * bw).toInt().coerceIn(1, bw - 2)
        val xEnd = ((r.right - r.width * 0.18f) * bw).toInt().coerceIn(xStart + 1, bw - 1)
        val yStart = ((r.top + r.height * 0.04f) * bh).toInt().coerceIn(0, bh - 2)
        val yEnd = ((r.bottom - r.height * 0.04f) * bh).toInt().coerceIn(yStart + 1, bh - 1)
        val spanY = (yEnd - yStart).coerceAtLeast(1)
        val stepY = max(1, spanY / 90)

        var bestStart = -1
        var bestEnd = -1
        var curStart = -1

        val colStride = max(1, max(3, (bw * 0.0045f).toInt()) / 2)
        for (x in xStart..xEnd step colStride) {
            var uniformCount = 0
            var totalSamples = 0

            var y = yStart
            while (y < yEnd) {
                val c = bitmap.getPixel(x, y)
                val luma = 0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)
                val sat = max(Color.red(c), max(Color.green(c), Color.blue(c))) -
                    min(Color.red(c), min(Color.green(c), Color.blue(c)))
                val isGutterPixel = isMatchingGutterPixel(luma, sat, profile)
                if (isGutterPixel) uniformCount++
                totalSamples++
                y += stepY
            }

            val ratio = uniformCount.toFloat() / totalSamples.coerceAtLeast(1)
            val isGutterCol = ratio >= 0.86f

            if (isGutterCol) {
                if (curStart == -1) curStart = x
            } else if (curStart != -1) {
                val widthPx = x - curStart
                if (widthPx > (bestEnd - bestStart)) {
                    bestStart = curStart
                    bestEnd = x
                }
                curStart = -1
            }
        }
        if (curStart != -1 && (xEnd - curStart) > (bestEnd - bestStart)) {
            bestStart = curStart
            bestEnd = xEnd
        }

        val minGutterPx = max(3, (bw * 0.0045f).toInt())
        if (bestStart != -1 && (bestEnd - bestStart) >= minGutterPx) {
            return (bestStart.toFloat() / bw) to (bestEnd.toFloat() / bw)
        }
        return null
    }

    private fun findBestHorizontalGutter(
        bitmap: Bitmap,
        r: Rect,
        profile: ComicVisualProfile
    ): Pair<Float, Float>? {
        val bw = bitmap.width
        val bh = bitmap.height
        val yStart = ((r.top + r.height * 0.18f) * bh).toInt().coerceIn(1, bh - 2)
        val yEnd = ((r.bottom - r.height * 0.18f) * bh).toInt().coerceIn(yStart + 1, bh - 1)
        val xStart = ((r.left + r.width * 0.04f) * bw).toInt().coerceIn(0, bw - 2)
        val xEnd = ((r.right - r.width * 0.04f) * bw).toInt().coerceIn(xStart + 1, bw - 1)
        val spanX = (xEnd - xStart).coerceAtLeast(1)
        val stepX = max(1, spanX / 90)

        var bestStart = -1
        var bestEnd = -1
        var curStart = -1

        val rowStride = max(1, max(3, (bh * 0.0045f).toInt()) / 2)
        for (y in yStart..yEnd step rowStride) {
            var uniformCount = 0
            var totalSamples = 0

            var x = xStart
            while (x < xEnd) {
                val c = bitmap.getPixel(x, y)
                val luma = 0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)
                val sat = max(Color.red(c), max(Color.green(c), Color.blue(c))) -
                    min(Color.red(c), min(Color.green(c), Color.blue(c)))
                val isGutterPixel = isMatchingGutterPixel(luma, sat, profile)
                if (isGutterPixel) uniformCount++
                totalSamples++
                x += stepX
            }

            val ratio = uniformCount.toFloat() / totalSamples.coerceAtLeast(1)
            val isGutterRow = ratio >= 0.86f

            if (isGutterRow) {
                if (curStart == -1) curStart = y
            } else if (curStart != -1) {
                val heightPx = y - curStart
                if (heightPx > (bestEnd - bestStart)) {
                    bestStart = curStart
                    bestEnd = y
                }
                curStart = -1
            }
        }
        if (curStart != -1 && (yEnd - curStart) > (bestEnd - bestStart)) {
            bestStart = curStart
            bestEnd = yEnd
        }

        val minGutterPx = max(3, (bh * 0.0045f).toInt())
        if (bestStart != -1 && (bestEnd - bestStart) >= minGutterPx) {
            return (bestStart.toFloat() / bh) to (bestEnd.toFloat() / bh)
        }
        return null
    }

    private fun Rect.toQuadPolygon(): List<RawPoint> = listOf(
        RawPoint(left, top),
        RawPoint(right, top),
        RawPoint(right, bottom),
        RawPoint(left, bottom)
    )
}
