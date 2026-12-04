package com.thehub.reader.vision

import android.content.Context
import androidx.compose.ui.geometry.Rect
import com.thehub.reader.model.DetectedBubble
import com.thehub.reader.model.DetectedPanel
import com.thehub.reader.model.RawPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Caché persistente en disco para detecciones (viñetas, polígonos de globos y texto OCR)
 * indexada por huella digital del cómic y número de página.
 * Evita recalcular TFLite + Moore-Neighbor + ML Kit al volver a abrir o cambiar de página.
 */
class VisionDiskCache(context: Context) {

    private val rootDir = File(context.applicationContext.cacheDir, "vision_cache").apply { mkdirs() }

    suspend fun read(
        comicFingerprint: String,
        pageIndex: Int
    ): Pair<List<DetectedPanel>, List<DetectedBubble>>? = withContext(Dispatchers.IO) {
        val file = pageFile(comicFingerprint, pageIndex)
        if (!file.exists()) return@withContext null
        runCatching {
            val root = JSONObject(file.readText())
            if (root.optInt("v", 0) != CACHE_VERSION) return@runCatching null

            val panelsJson = root.optJSONArray("panels") ?: JSONArray()
            val panels = ArrayList<DetectedPanel>(panelsJson.length())
            for (i in 0 until panelsJson.length()) {
                val p = panelsJson.getJSONObject(i)
                panels.add(
                    DetectedPanel(
                        id = p.getInt("id"),
                        bounds = rectFromJson(p.getJSONObject("b")),
                        polygon = pointsFromJson(p.getJSONArray("poly"))
                    )
                )
            }

            val bubblesJson = root.optJSONArray("bubbles") ?: JSONArray()
            val bubbles = ArrayList<DetectedBubble>(bubblesJson.length())
            for (i in 0 until bubblesJson.length()) {
                val b = bubblesJson.getJSONObject(i)
                val ocr = if (b.isNull("ocr")) null else b.optString("ocr").takeIf { it.isNotEmpty() }
                bubbles.add(
                    DetectedBubble(
                        id = b.getInt("id"),
                        bounds = rectFromJson(b.getJSONObject("b")),
                        polygon = pointsFromJson(b.getJSONArray("poly")),
                        ocrText = ocr,
                        confidence = b.optDouble("c", 1.0).toFloat()
                    )
                )
            }
            panels to bubbles
        }.getOrNull()
    }

    suspend fun write(
        comicFingerprint: String,
        pageIndex: Int,
        panels: List<DetectedPanel>,
        bubbles: List<DetectedBubble>
    ) {
        withContext(Dispatchers.IO) {
            runCatching {
            val file = pageFile(comicFingerprint, pageIndex)
            file.parentFile?.mkdirs()

            val root = JSONObject().apply {
                put("v", CACHE_VERSION)
                put("panels", JSONArray().apply {
                    panels.forEach { p ->
                        put(JSONObject().apply {
                            put("id", p.id)
                            put("b", rectToJson(p.bounds))
                            put("poly", pointsToJson(p.polygon))
                        })
                    }
                })
                put("bubbles", JSONArray().apply {
                    bubbles.forEach { b ->
                        put(JSONObject().apply {
                            put("id", b.id)
                            put("b", rectToJson(b.bounds))
                            put("poly", pointsToJson(b.polygon))
                            if (b.ocrText != null) put("ocr", b.ocrText) else put("ocr", JSONObject.NULL)
                            put("c", b.confidence.toDouble())
                        })
                    }
                })
            }

            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(root.toString())
            if (!tmp.renameTo(file)) {
                file.writeText(root.toString())
                tmp.delete()
            }
            trimCacheIfNeeded()
        }
        }
    }

    fun deleteComicCache(comicFingerprint: String) {
        val dir = File(rootDir, sanitizeKey(comicFingerprint))
        if (dir.exists()) dir.deleteRecursively()
    }

    private fun pageFile(comicFingerprint: String, pageIndex: Int): File =
        File(File(rootDir, sanitizeKey(comicFingerprint)), "p_$pageIndex.json")

    private fun sanitizeKey(raw: String): String =
        raw.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(80)

    private fun trimCacheIfNeeded() {
        val dirs = rootDir.listFiles()?.filter { it.isDirectory } ?: return
        var totalSize = 0L
        val entries = dirs.map { dir ->
            val files = dir.listFiles().orEmpty()
            val dirSize = files.sumOf { it.length() }
            totalSize += dirSize
            val lastMod = files.maxOfOrNull { it.lastModified() } ?: dir.lastModified()
            Triple(dir, dirSize, lastMod)
        }.sortedBy { it.third }

        if (totalSize <= MAX_CACHE_BYTES) return
        for ((dir, dirSize, _) in entries) {
            if (totalSize <= MAX_CACHE_BYTES * 3 / 4) break
            dir.deleteRecursively()
            totalSize -= dirSize
        }
    }

    private fun rectToJson(r: Rect): JSONObject = JSONObject().apply {
        put("l", r.left.toDouble())
        put("t", r.top.toDouble())
        put("r", r.right.toDouble())
        put("b", r.bottom.toDouble())
    }

    private fun rectFromJson(o: JSONObject): Rect = Rect(
        left = o.getDouble("l").toFloat(),
        top = o.getDouble("t").toFloat(),
        right = o.getDouble("r").toFloat(),
        bottom = o.getDouble("b").toFloat()
    )

    private fun pointsToJson(points: List<RawPoint>): JSONArray = JSONArray().apply {
        points.forEach { pt ->
            put(pt.x.toDouble())
            put(pt.y.toDouble())
        }
    }

    private fun pointsFromJson(arr: JSONArray): List<RawPoint> {
        val out = ArrayList<RawPoint>(arr.length() / 2)
        var i = 0
        while (i + 1 < arr.length()) {
            out.add(RawPoint(arr.getDouble(i).toFloat(), arr.getDouble(i + 1).toFloat()))
            i += 2
        }
        return out
    }

    private companion object {
        const val CACHE_VERSION = 2
        const val MAX_CACHE_BYTES = 48L * 1024L * 1024L
    }
}
