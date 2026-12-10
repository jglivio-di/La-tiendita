package com.thehub.reader.vision

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import com.thehub.reader.viewmodel.ComicPageSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min

enum class ComicColorMode {
    BW_INK,
    FULL_COLOR
}

enum class GutterTheme {
    WHITE_GUTTER,
    DARK_BLEED
}

enum class ComicPageFormat {
    STANDARD_PAGE,
    DOUBLE_SPREAD,
    WEBTOON_STRIP
}

data class ComicVisualProfile(
    val colorMode: ComicColorMode = ComicColorMode.FULL_COLOR,
    val gutterTheme: GutterTheme = GutterTheme.WHITE_GUTTER,
    val pageFormat: ComicPageFormat = ComicPageFormat.STANDARD_PAGE,
    val meanChroma: Float = 0f,
    val colorfulPixelRatio: Float = 0f,
    val borderLuminance: Float = 255f,
    val medianAspectRatio: Float = 0.67f,
    val sampledPages: Int = 0
) {
    val cacheTag: String
        get() {
            val c = if (colorMode == ComicColorMode.BW_INK) "bw" else "color"
            val g = if (gutterTheme == GutterTheme.DARK_BLEED) "dark" else "white"
            val f = when (pageFormat) {
                ComicPageFormat.STANDARD_PAGE -> "std"
                ComicPageFormat.DOUBLE_SPREAD -> "spread"
                ComicPageFormat.WEBTOON_STRIP -> "webtoon"
            }
            return "${c}_${g}_${f}"
        }

    val summaryLabel: String
        get() {
            val c = if (colorMode == ComicColorMode.BW_INK) "B&N" else "Color"
            val g = if (gutterTheme == GutterTheme.DARK_BLEED) "Calle oscura" else "Calle blanca"
            val f = when (pageFormat) {
                ComicPageFormat.STANDARD_PAGE -> "Página estándar"
                ComicPageFormat.DOUBLE_SPREAD -> "Doble página"
                ComicPageFormat.WEBTOON_STRIP -> "Tira vertical"
            }
            return "$c · $g · $f"
        }

    companion object {
        val DEFAULT = ComicVisualProfile()
    }
}

object ComicStyleProfiler {

    private const val SAMPLE_MAX_SIDE_PX = 240
    private const val BORDER_BAND_RATIO = 0.035f

    private data class PageMetrics(
        val aspectRatio: Float,
        val meanChroma: Float,
        val colorfulRatio: Float,
        val borderLuminance: Float,
        val darkBorderRatio: Float
    )

    fun selectSampleIndices(pageCount: Int, maxSamples: Int = 3): List<Int> {
        if (pageCount <= 0) return emptyList()
        if (pageCount == 1) return listOf(0)
        val firstInterior = 1
        val lastInterior = pageCount - 1
        if (firstInterior == lastInterior || maxSamples <= 1) return listOf(firstInterior)

        val span = lastInterior - firstInterior
        val count = min(maxSamples, span + 1)
        if (count == 2) return listOf(firstInterior, lastInterior)

        val mid = firstInterior + span / 2
        val late = max(firstInterior + 1, lastInterior - max(1, span / 6))
        return listOf(firstInterior, mid, late).distinct().sorted()
    }

    suspend fun profile(
        source: ComicPageSource,
        maxSamples: Int = 3
    ): ComicVisualProfile = withContext(Dispatchers.Default) {
        val indices = selectSampleIndices(source.pageCount, maxSamples)
        if (indices.isEmpty()) return@withContext ComicVisualProfile.DEFAULT

        val bitmaps = ArrayList<Bitmap>(indices.size)
        for (idx in indices) {
            try {
                val img = source.loadThumbnailBitmap(idx, SAMPLE_MAX_SIDE_PX)
                    ?: source.loadPageBitmap(idx)
                bitmaps.add(img.asAndroidBitmap())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
        }
        analyzeBitmaps(bitmaps)
    }

    fun analyzeBitmaps(bitmaps: List<Bitmap>): ComicVisualProfile {
        val valid = bitmaps.filter { it.width > 0 && it.height > 0 && !it.isRecycled }
        if (valid.isEmpty()) return ComicVisualProfile.DEFAULT

        val metrics = valid.map { analyzeSingleBitmap(it) }
        val medianAspect = medianOf(metrics.map { it.aspectRatio })
        val medianChroma = medianOf(metrics.map { it.meanChroma })
        val medianColorful = medianOf(metrics.map { it.colorfulRatio })
        val medianBorderLuma = medianOf(metrics.map { it.borderLuminance })
        val medianDarkBorder = medianOf(metrics.map { it.darkBorderRatio })

        val colorMode = if (medianColorful < 0.055f && medianChroma < 14f) {
            ComicColorMode.BW_INK
        } else {
            ComicColorMode.FULL_COLOR
        }

        val gutterTheme = if (
            medianBorderLuma < 118f ||
            (medianDarkBorder > 0.52f && medianBorderLuma < 155f)
        ) {
            GutterTheme.DARK_BLEED
        } else {
            GutterTheme.WHITE_GUTTER
        }

        val pageFormat = when {
            medianAspect < 0.48f -> ComicPageFormat.WEBTOON_STRIP
            medianAspect >= 1.32f -> ComicPageFormat.DOUBLE_SPREAD
            else -> ComicPageFormat.STANDARD_PAGE
        }

        return ComicVisualProfile(
            colorMode = colorMode,
            gutterTheme = gutterTheme,
            pageFormat = pageFormat,
            meanChroma = medianChroma,
            colorfulPixelRatio = medianColorful,
            borderLuminance = medianBorderLuma,
            medianAspectRatio = medianAspect,
            sampledPages = metrics.size
        )
    }

    private fun analyzeSingleBitmap(bitmap: Bitmap): PageMetrics {
        val w = bitmap.width
        val h = bitmap.height
        val aspectRatio = w.toFloat() / h.coerceAtLeast(1).toFloat()

        val stepX = max(1, w / 120)
        val stepY = max(1, h / 160)
        val rowBuffer = IntArray(w)

        var sampledPixels = 0
        var chromaSum = 0.0
        var colorfulPixels = 0

        val borderX = max(2, (w * BORDER_BAND_RATIO).toInt())
        val borderY = max(2, (h * BORDER_BAND_RATIO).toInt())
        var borderPixels = 0
        var borderLumaSum = 0.0
        var darkBorderPixels = 0

        var y = 0
        while (y < h) {
            bitmap.getPixels(rowBuffer, 0, w, 0, y, w, 1)
            val isTopOrBottomBorder = y < borderY || y >= h - borderY
            var x = 0
            while (x < w) {
                val c = rowBuffer[x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF

                val maxC = max(r, max(g, b))
                val minC = min(r, min(g, b))
                val chroma = maxC - minC
                val sat = if (maxC > 0) chroma.toFloat() / maxC.toFloat() else 0f

                sampledPixels++
                chromaSum += chroma
                if (chroma >= 28 && sat >= 0.18f && maxC in 25..245) {
                    colorfulPixels++
                }

                if (isTopOrBottomBorder || x < borderX || x >= w - borderX) {
                    val luma = 0.299f * r + 0.587f * g + 0.114f * b
                    borderPixels++
                    borderLumaSum += luma
                    if (luma < 85f) darkBorderPixels++
                }
                x += stepX
            }
            y += stepY
        }

        val safeTotal = sampledPixels.coerceAtLeast(1)
        val safeBorder = borderPixels.coerceAtLeast(1)
        return PageMetrics(
            aspectRatio = aspectRatio,
            meanChroma = (chromaSum / safeTotal).toFloat(),
            colorfulRatio = colorfulPixels.toFloat() / safeTotal.toFloat(),
            borderLuminance = (borderLumaSum / safeBorder).toFloat(),
            darkBorderRatio = darkBorderPixels.toFloat() / safeBorder.toFloat()
        )
    }

    private fun medianOf(values: List<Float>): Float {
        if (values.isEmpty()) return 0f
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) * 0.5f
    }
}
