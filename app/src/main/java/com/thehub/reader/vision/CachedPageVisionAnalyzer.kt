package com.thehub.reader.vision

import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import com.thehub.reader.model.DetectedBubble
import com.thehub.reader.model.DetectedPanel
import com.thehub.reader.model.ReadingDirection
import com.thehub.reader.viewmodel.PageVisionAnalyzer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable

/**
 * Patrón Decorator (GoF Cap. 2.4 / Cap. 4):
 * Envuelve cualquier [PageVisionAnalyzer] (por ejemplo [LocalPageVisionAnalyzer] respaldado por
 * [EnsembleComicObjectDetector]) añadiendo caché multinivel (L1 RAM via [LruCache] + L2 disco
 * via [VisionDiskCache]) indexada por huella del cómic, firma del ensemble y sentido de lectura.
 */
class CachedPageVisionAnalyzer(
    private val delegate: PageVisionAnalyzer,
    private val diskCache: VisionDiskCache? = null,
    private val fingerprintProvider: () -> String,
    private val detectorSignature: String = "ensemble_v1",
    private val directionProvider: () -> ReadingDirection = { ReadingDirection.LTR },
    maxMemoryEntries: Int = 24
) : PageVisionAnalyzer, Closeable {

    private val memoryCache = LruCache<String, Pair<List<DetectedPanel>, List<DetectedBubble>>>(maxMemoryEntries)

    override suspend fun analyzePage(
        pageIndex: Int,
        bitmap: ImageBitmap
    ): Pair<List<DetectedPanel>, List<DetectedBubble>> {
        val rawFingerprint = fingerprintProvider()
        val dirTag = directionProvider().name
        val scopedFingerprint = "${rawFingerprint}__${detectorSignature}__$dirTag"
        val memKey = "$scopedFingerprint#$pageIndex"

        memoryCache.get(memKey)?.let { return it }

        if (diskCache != null) {
            diskCache.read(scopedFingerprint, pageIndex)?.let { diskHit ->
                memoryCache.put(memKey, diskHit)
                return diskHit
            }
        }

        val computed = withContext(Dispatchers.Default) {
            delegate.analyzePage(pageIndex, bitmap)
        }
        memoryCache.put(memKey, computed)
        diskCache?.write(scopedFingerprint, pageIndex, computed.first, computed.second)
        return computed
    }

    fun evictMemory() {
        memoryCache.evictAll()
    }

    fun deletePersistedComic(comicId: String) {
        for (dir in ReadingDirection.entries) {
            diskCache?.deleteComicCache("${comicId}__${detectorSignature}__${dir.name}")
        }
        diskCache?.deleteComicCache("${comicId}__$detectorSignature")
        diskCache?.deleteComicCache(comicId)
    }

    override fun close() {
        memoryCache.evictAll()
        (delegate as? Closeable)?.close()
    }
}
