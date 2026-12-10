package com.thehub.reader.render

import android.app.ActivityManager
import android.content.Context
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
 * Fuente vectorial o personalizada (p. ej. PDF) capaz de renderizar directamente una región
 * normalizada a la resolución exacta pedida sin pasar por bytes intermedios.
 */
interface DirectHighResRegionCapableSource {
    suspend fun renderDirectRegion(
        pageIndex: Int,
        normalizedRect: Rect,
        targetWidthPx: Int,
        targetHeightPx: Int
    ): HighResPatch?
}

/**
 * Motor de renderizado bajo demanda por regiones (ROI / Tile Renderer):
 *
 * Dimensiona automáticamente sus cachés LRU según `ActivityManager.getMemoryClass()` para evitar
 * OutOfMemoryError en dispositivos modestos y aprovechar dispositivos con más RAM.
 */
class HighResRegionRenderer(context: Context? = null) {

    private data class PageMeta(
        val width: Int,
        val height: Int,
        val bytes: ByteArray
    )

    private val memoryClassMb: Int = run {
        val am = context?.applicationContext?.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        (am?.memoryClass ?: 192).coerceAtLeast(96)
    }

    private val rawBytesCacheMaxBytes: Int =
        (memoryClassMb * 1024 * 1024 / 14).coerceIn(10 * 1024 * 1024, 24 * 1024 * 1024)

    private val patchCacheMaxBytes: Int =
        (memoryClassMb * 1024 * 1024 / 12).coerceIn(14 * 1024 * 1024, 32 * 1024 * 1024)

    private val rawBytesCache = object : LruCache<String, PageMeta>(rawBytesCacheMaxBytes) {
        override fun sizeOf(key: String, value: PageMeta): Int = value.bytes.size
    }

    private val patchCache = object : LruCache<String, HighResPatch>(patchCacheMaxBytes) {
        override fun sizeOf(key: String, value: HighResPatch): Int =
            value.bitmap.width * value.bitmap.height * 4
    }

    private val decodeMutex = Mutex()
    private val metaMutex = Mutex()

    fun clear() {
        rawBytesCache.evictAll()
        patchCache.evictAll()
    }

    /**
     * Precarga en segundo plano los bytes comprimidos y dimensiones reales de [pageIndex]
     * para que el primer zoom/viñeta sea instantáneo.
     */
    suspend fun prewarmPage(
        sourceId: String,
        pageIndex: Int,
        source: HighResRegionCapableSource
    ) {
        withContext(Dispatchers.IO) {
            getOrLoadMeta(sourceId, pageIndex, source)
        }
    }

    suspend fun renderRegion(
        sourceId: String,
        pageIndex: Int,
        source: Any,
        normalizedRect: Rect,
        targetWidthPx: Int,
        targetHeightPx: Int
    ): HighResPatch? = try {
        renderRegionUnsafe(sourceId, pageIndex, source, normalizedRect, targetWidthPx, targetHeightPx)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (t: Throwable) {
        // Archivo cerrado, entrada ilegible, OOM al decodificar...: se devuelve null (sin parche HD)
        android.util.Log.w("HighResRegionRenderer", "No se pudo renderizar la región", t)
        null
    }

    private suspend fun renderRegionUnsafe(
        sourceId: String,
        pageIndex: Int,
        source: Any,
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

        val qLeft = (clamped.left * 200f).roundToInt()
        val qTop = (clamped.top * 200f).roundToInt()
        val qRight = (clamped.right * 200f).roundToInt()
        val qBottom = (clamped.bottom * 200f).roundToInt()
        val patchKey = "$sourceId#$pageIndex#$qLeft,$qTop,$qRight,$qBottom#${reqW}x$reqH"

        patchCache.get(patchKey)?.let { return@withContext it }

        if (source is DirectHighResRegionCapableSource) {
            return@withContext decodeMutex.withLock {
                patchCache.get(patchKey)?.let { return@withLock it }
                val direct = source.renderDirectRegion(pageIndex, clamped, reqW, reqH)
                    ?: return@withLock null
                patchCache.put(patchKey, direct)
                direct
            }
        }

        val byteSource = source as? HighResRegionCapableSource ?: return@withContext null
        val meta = getOrLoadMeta(sourceId, pageIndex, byteSource) ?: return@withContext null

        val srcLeft = (clamped.left * meta.width).toInt().coerceIn(0, meta.width - 2)
        val srcTop = (clamped.top * meta.height).toInt().coerceIn(0, meta.height - 2)
        val srcRight = ceil(clamped.right * meta.width).toInt().coerceIn(srcLeft + 2, meta.width)
        val srcBottom = ceil(clamped.bottom * meta.height).toInt().coerceIn(srcTop + 2, meta.height)

        val regionW = srcRight - srcLeft
        val regionH = srcBottom - srcTop
        if (regionW < 8 || regionH < 8) return@withContext null

        var sample = 1
        while (regionW / (sample * 2) >= reqW && regionH / (sample * 2) >= reqH) {
            sample *= 2
        }
        // Región chica (globo de texto en punch-in): muestreo nativo 1:1 para que la tipografía
        // conserve bordes limpios; el costo es bajo porque se decodifica muy poca superficie.
        if (regionW.toLong() * regionH <= NATIVE_SAMPLE_MAX_PIXELS) sample = 1
        // Tope de memoria: ningún parche supera ~4,5 MP (18 MB) aunque la región sea enorme.
        while ((regionW / sample).toLong() * (regionH / sample) > MAX_PATCH_PIXELS && sample < 32) {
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

        return metaMutex.withLock {
            rawBytesCache.get(key)?.let { return@withLock it }
            val bytes = source.readRawPageBytes(pageIndex) ?: return@withLock null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withLock null

            val meta = PageMeta(bounds.outWidth, bounds.outHeight, bytes)
            rawBytesCache.put(key, meta)
            meta
        }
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

/** Regiones de hasta ~2 MP (p. ej. un globo) se decodifican siempre con inSampleSize = 1. */
private const val NATIVE_SAMPLE_MAX_PIXELS = 2_000_000L
private const val MAX_PATCH_PIXELS = 4_500_000L
