package com.thehub.reader.cache

import androidx.compose.ui.geometry.Rect
import com.thehub.reader.model.DetectedBubble
import com.thehub.reader.model.DetectedPanel
import com.thehub.reader.model.RawPoint
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Caché liviana por archivo: guarda en disco (JSON, unos KB por página) las viñetas, globos y
 * texto OCR ya detectados. Al reabrir el cómic no se re-analiza y los pasos salen idénticos, lo que
 * hace exacto el "retomar página + paso". NO guarda imágenes.
 *
 * Si cambian los modelos o la lógica de detección, subir [VERSION] para invalidar lo guardado.
 */
class AnalysisCache(private val root: File, private val maxComics: Int = 6) {

    private val versionDir = File(root, "v$VERSION")

    fun load(comicId: String, pageCount: Int, page: Int): Pair<List<DetectedPanel>, List<DetectedBubble>>? =
        runCatching {
            val file = pageFile(comicId, pageCount, page)
            if (!file.exists()) return null
            val json = JSONObject(file.readText())
            val panels = json.getJSONArray("panels").let { arr ->
                (0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i)
                    DetectedPanel(o.getInt("id"), readRect(o.getJSONArray("b")), readPoints(o.getJSONArray("p")))
                }
            }
            val bubbles = json.getJSONArray("bubbles").let { arr ->
                (0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i)
                    DetectedBubble(
                        id = o.getInt("id"),
                        bounds = readRect(o.getJSONArray("b")),
                        polygon = readPoints(o.getJSONArray("p")),
                        ocrText = if (o.has("t")) o.getString("t") else null,
                        confidence = o.optDouble("c", 1.0).toFloat()
                    )
                }
            }
            panels to bubbles
        }.getOrNull()

    fun save(
        comicId: String,
        pageCount: Int,
        page: Int,
        result: Pair<List<DetectedPanel>, List<DetectedBubble>>
    ) {
        runCatching {
            val dir = comicDir(comicId, pageCount)
            if (!dir.exists()) {
                dir.mkdirs()
                prune()
            }
            val json = JSONObject()
            json.put("panels", JSONArray().apply {
                result.first.forEach { p ->
                    put(JSONObject().put("id", p.id).put("b", rectArray(p.bounds)).put("p", pointArray(p.polygon)))
                }
            })
            json.put("bubbles", JSONArray().apply {
                result.second.forEach { b ->
                    val o = JSONObject().put("id", b.id).put("b", rectArray(b.bounds))
                        .put("p", pointArray(b.polygon)).put("c", b.confidence.toDouble())
                    if (b.ocrText != null) o.put("t", b.ocrText)
                    put(o)
                }
            })
            val target = pageFile(comicId, pageCount, page)
            val tmp = File(target.path + ".tmp")
            tmp.writeText(json.toString())
            if (!tmp.renameTo(target)) {
                target.writeText(json.toString())
                tmp.delete()
            }
        }
    }

    private fun comicDir(comicId: String, pageCount: Int) =
        File(versionDir, "${comicId.hashCode().toUInt().toString(16)}_$pageCount")

    private fun pageFile(comicId: String, pageCount: Int, page: Int) =
        File(comicDir(comicId, pageCount), "$page.json")

    /** Deja solo los [maxComics] cómics más recientes y borra versiones viejas del formato. */
    private fun prune() {
        root.listFiles()?.filter { it.isDirectory && it.name != versionDir.name }?.forEach { it.deleteRecursively() }
        val dirs = versionDir.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.lastModified() } ?: return
        dirs.drop(maxComics).forEach { it.deleteRecursively() }
    }

    private fun rectArray(r: Rect) = JSONArray().put(r.left.toDouble()).put(r.top.toDouble())
        .put(r.right.toDouble()).put(r.bottom.toDouble())

    private fun readRect(a: JSONArray) = Rect(
        a.getDouble(0).toFloat(), a.getDouble(1).toFloat(), a.getDouble(2).toFloat(), a.getDouble(3).toFloat()
    )

    private fun pointArray(points: List<RawPoint>) = JSONArray().apply {
        points.forEach { put(it.x.toDouble()); put(it.y.toDouble()) }
    }

    private fun readPoints(a: JSONArray): List<RawPoint> =
        (0 until a.length() / 2).map { i -> RawPoint(a.getDouble(2 * i).toFloat(), a.getDouble(2 * i + 1).toFloat()) }

    companion object {
        const val VERSION = 1
    }
}
