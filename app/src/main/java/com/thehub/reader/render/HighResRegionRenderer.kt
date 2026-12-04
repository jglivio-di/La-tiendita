package com.thehub.reader.render

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.os.Build
import android.util.LruCache
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Recorte decodificado a resolución nativa (sin downsampling de página completa)
 * para una región normalizada [normalizedRect] de la página [pageIndex].
 */
data class HighResPatch(
    val pageIndex: Int,
    val normalizedRect: Rect,
    val bitmap: ImageBitmap
)

/**
 * Fuente capaz de entregar los bytes originales de una página para decodificación por regiones
 * a máxima nitidez (BitmapRegionDecoder).
 */
interface HighResRegionCapableSource {
    suspend fun readRawPageBytes(pageIndex: Int): ByteArray?
}

/**
 * Motor de renderizado bajo demanda por regiones (ROI / Tile Renderer):
 *
 * Para evitar consumir demasiada RAM en páginas grandes (2500–4500 px), la vista general usa
 * un bitmap muestreado (`MAX_SIDE_PX`). Al hacer zoom en una viñeta, un globo o pellizcar
 * libremente, este motor decodifica ÚNICAMENTE el rectángulo visible directo desde los bytes
 * originales (JPG/PNG/WEBP) usando `BitmapRegionDecoder` a resolución nativa 1:1.
 */
class HighResRegionRenderer {

    private data class PageMeta(
        val width: Int,
        val height: Int,
        val bytes: ByteArray
    )

    // Caché en memoria de bytes comprimidos de páginas recientes (máx ~20 MB)
    private val rawBytesCache = object : LruCache<String, PageMeta>(20 * 1024 * 1024) {
        override fun sizeOf(key: String, value: PageMeta): Int = value.bytes.size
    }

    // Caché de parches ya decodificados (máx ~24 MB de píxeles)
    private val patchCache = object : LruCache<String, HighResPatch>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: HighResPatch): Int =
            value.bitmap.width * value.bitmap.height * 4
    }

    private val decodeMutex = Mutex()

    fun clear() {
        rawBytesCache.evictAll()
        patchCache.evictAll()
    }

    /**
     * Decodifica a resolución nativa la región [normalizedRect] de [pageIndex] ajustada a las
     * dimensiones físicas de pantalla [targetWidthPx] x [targetHeightPx].
     */
    suspend fun renderRegion(
        sourceId: String,
        pageIndex: Int,
        source: HighResRegionCapableSource,
        normalizedRect: Rect,
        targetWidthPx: Int,
        targetHeightPx: Int
    ): HighResPatch? = withContext(Dispatchers.IO) {
        val clamped = Rect(
            left = normalizedRect.left.coerceIn(0f, 0.99f),
            top = normalizedRect.top.coerceIn(0f, 0.99f),
            right = normalizedRect.right.coerceIn(0.01f, 1f),
            bottom = normalizedRect.bottom.coerceIn(0.01f, 1f)
        )
        if (clamped.width <= 0.01f || clamped.height <= 0.01f) return@withContext null

        val reqW = targetWidthPx.coerceIn(128, 2800)
        val reqH = targetHeightPx.coerceIn(128, 2800)

        // Cuantizamos levemente la clave para reutilizar parches en micro-ajustes de paneo
        val qLeft = (clamped.left * 200f).roundToInt()
        val qTop = (clamped.top * 200f).roundToInt()
        val qRight = (clamped.right * 200f).roundToInt()
        val qBottom = (clamped.bottom * 200f).roundToInt()
        val patchKey = "$sourceId#$pageIndex#$qLeft,$qTop,$qRight,$qBottom#${reqW}x$reqH"

        patchCache.get(patchKey)?.let { return@withContext it }

        val meta = getOrLoadMeta(sourceId, pageIndex, source) ?: return@withContext null

        val srcLeft = (clamped.left * meta.width).toInt().coerceIn(0, meta.width - 2)
        val srcTop = (clamped.top * meta.height).toInt().coerceIn(0, meta.height - 2)
        val srcRight = ceil(clamped.right * meta.width).toInt().coerceIn(srcLeft + 2, meta.width)
        val srcBottom = ceil(clamped.bottom * meta.height).toInt().coerceIn(srcTop + 2, meta.height)

        val regionW = srcRight - srcLeft
        val regionH = srcBottom - srcTop
        if (regionW < 8 || regionH < 8) return@withContext null

        // inSampleSize calculado sobre la REGIÓN y los píxeles de pantalla -> nitidez 1:1
        var sample = 1
        while (regionW / (sample * 2) >= reqW && regionH / (sample * 2) >= reqH) {
            sample *= 2
        }

        val exactRect = Rect(
            left = srcLeft.toFloat() / meta.width,
            top = srcTop.toFloat() / meta.height,
            right = srcRight.toFloat() / meta.width,
            bottom = srcBottom.toFloat() / meta.height
        )

        decodeMutex.withLock {
            patchCache.get(patchKey)?.let { return@withLock it }

            val decodedBitmap = decodeSubRect(
                bytes = meta.bytes,
                rect = android.graphics.Rect(srcLeft, srcTop, srcRight, srcBottom),
                sampleSize = sample
            ) ?: return@withLock null

            val patch = HighResPatch(
                pageIndex = pageIndex,
                normalizedRect = exactRect,
                bitmap = decodedBitmap.asImageBitmap()
            )
            patchCache.put(patchKey, patch)
            patch
        }
    }

    private suspend fun getOrLoadMeta(
        sourceId: String,
        pageIndex: Int,
        source: HighResRegionCapableSource
    ): PageMeta? {
        val key = "$sourceId#$pageIndex"
        rawBytesCache.get(key)?.let { return it }

        val bytes = source.readRawPageBytes(pageIndex) ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val meta = PageMeta(bounds.outWidth, bounds.outHeight, bytes)
        rawBytesCache.put(key, meta)
        return meta
    }

    @Suppress("DEPRECATION")
    private fun decodeSubRect(
        bytes: ByteArray,
        rect: android.graphics.Rect,
        sampleSize: Int
    ): Bitmap? = runCatching {
        val decoder = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            BitmapRegionDecoder.newInstance(bytes, 0, bytes.size)
        } else {
            BitmapRegionDecoder.newInstance(ByteArrayInputStream(bytes), false)
        }) ?: return@runCatching null
        try {
            val opts = BitmapFactory.Options().apply {
                inSampleSize = max(1, sampleSize)
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inDither = false
            }
            decoder.decodeRegion(rect, opts)
        } finally {
            decoder.recycle()
        }
    }.getOrNull()
}
