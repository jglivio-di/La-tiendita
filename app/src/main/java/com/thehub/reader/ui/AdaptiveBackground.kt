package com.thehub.reader.ui

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import com.thehub.reader.model.CameraStep

/**
 * Fondo adaptativo (golpe dramático del motion manga): se muestrea el perímetro de la región activa
 * (viñeta, o la página en vista completa) y el fondo de pantalla pasa a negro en escenas oscuras y a
 * blanco en escenas claras. Se usa la mediana del perímetro, inset 3%, para ignorar el trazo negro de
 * la propia viñeta.
 */
object AdaptiveBackground {

    /** Luminancia 0..1 del perímetro de la región activa, o -1 si no se pudo medir. */
    fun sampleLuminance(bitmap: ImageBitmap?, steps: List<CameraStep>, step: CameraStep): Float {
        if (bitmap == null) return -1f
        val region = when (step) {
            is CameraStep.PanelFocus -> step.normalizedBounds
            is CameraStep.BubbleZoom ->
                steps.filterIsInstance<CameraStep.PanelFocus>().firstOrNull { it.panelId == step.panelId }
                    ?.normalizedBounds ?: step.normalizedBounds
            else -> Rect(0f, 0f, 1f, 1f)
        }
        return runCatching { perimeterMedianLuma(bitmap, region) }.getOrDefault(-1f)
    }

    private fun perimeterMedianLuma(image: ImageBitmap, region: Rect): Float {
        val bmp = image.asAndroidBitmap()
        val w = bmp.width
        val h = bmp.height
        val insetX = region.width * 0.03f
        val insetY = region.height * 0.03f
        val l = ((region.left + insetX) * w).toInt().coerceIn(0, w - 1)
        val r = ((region.right - insetX) * w).toInt().coerceIn(l, w - 1)
        val t = ((region.top + insetY) * h).toInt().coerceIn(0, h - 1)
        val b = ((region.bottom - insetY) * h).toInt().coerceIn(t, h - 1)
        val samples = ArrayList<Float>(64)
        val n = 16
        for (i in 0 until n) {
            val fx = l + (r - l) * i / (n - 1).toFloat()
            val fy = t + (b - t) * i / (n - 1).toFloat()
            samples += luma(bmp.getPixel(fx.toInt(), t))
            samples += luma(bmp.getPixel(fx.toInt(), b))
            samples += luma(bmp.getPixel(l, fy.toInt()))
            samples += luma(bmp.getPixel(r, fy.toInt()))
        }
        samples.sort()
        return samples[samples.size / 2]
    }

    private fun luma(argb: Int): Float {
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return (0.299f * r + 0.587f * g + 0.114f * b) / 255f
    }

    /** Negro puro por debajo de ~0,28 y blanco por encima de ~0,62, con transición suave en medio. */
    fun colorFor(luminance: Float): Color {
        // Golpe seco como en el motion manga: escena oscura -> negro puro, clara -> blanco puro.
        // El crossfade lo hace animateColorAsState; aquí no hay grises intermedios.
        return if (luminance < 0.42f) Color.Black else Color.White
    }
}
