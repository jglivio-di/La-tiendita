package com.thehub.reader.library

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import com.thehub.reader.model.LibraryComicEntry
import com.thehub.reader.model.ReadingDirection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import kotlin.math.roundToInt

/**
 * Repositorio local de estantería: persiste el índice de cómics importados y
 * las portadas en miniatura (página 0) en el almacenamiento privado de la app.
 */
class ComicLibraryRepository(context: Context) {

    private val appContext = context.applicationContext
    private val indexFile = File(appContext.filesDir, "library_index.json")
    private val coversDir = File(appContext.filesDir, "covers").apply { mkdirs() }
    private val mutex = Mutex()

    suspend fun getAll(): List<LibraryComicEntry> = withContext(Dispatchers.IO) {
        mutex.withLock { readUnlocked().sortedByDescending { it.lastReadAt } }
    }

    suspend fun upsertComic(
        id: String,
        uriString: String,
        title: String,
        totalPages: Int,
        lastPage: Int,
        direction: ReadingDirection,
        formatLabel: String,
        coverBitmap: ImageBitmap? = null
    ): List<LibraryComicEntry> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val list = readUnlocked().toMutableList()
            val existingIdx = list.indexOfFirst { it.id == id || (uriString.isNotBlank() && it.uriString == uriString) }
            val existing = if (existingIdx >= 0) list[existingIdx] else null

            val coverPath = if (coverBitmap != null) {
                saveCoverThumbnail(id, coverBitmap) ?: existing?.coverPath
            } else {
                existing?.coverPath?.takeIf { File(it).exists() }
            }

            val updated = LibraryComicEntry(
                id = id,
                uriString = uriString,
                title = title,
                coverPath = coverPath,
                totalPages = totalPages.coerceAtLeast(1),
                lastPage = lastPage.coerceIn(0, (totalPages - 1).coerceAtLeast(0)),
                lastReadAt = System.currentTimeMillis(),
                direction = direction,
                formatLabel = formatLabel
            )

            if (existingIdx >= 0) {
                list[existingIdx] = updated
            } else {
                list.add(0, updated)
            }
            writeUnlocked(list)
            list.sortedByDescending { it.lastReadAt }
        }
    }

    suspend fun updateProgress(
        id: String,
        lastPage: Int,
        direction: ReadingDirection? = null
    ): List<LibraryComicEntry> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val list = readUnlocked().toMutableList()
            val idx = list.indexOfFirst { it.id == id }
            if (idx >= 0) {
                val curr = list[idx]
                list[idx] = curr.copy(
                    lastPage = lastPage.coerceIn(0, (curr.totalPages - 1).coerceAtLeast(0)),
                    lastReadAt = System.currentTimeMillis(),
                    direction = direction ?: curr.direction
                )
                writeUnlocked(list)
            }
            list.sortedByDescending { it.lastReadAt }
        }
    }

    suspend fun removeComic(id: String): List<LibraryComicEntry> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val list = readUnlocked().toMutableList()
            val removed = list.firstOrNull { it.id == id }
            list.removeAll { it.id == id }
            removed?.coverPath?.let { runCatching { File(it).delete() } }
            writeUnlocked(list)
            list.sortedByDescending { it.lastReadAt }
        }
    }

    private fun saveCoverThumbnail(id: String, imageBitmap: ImageBitmap): String? = runCatching {
        val src = imageBitmap.asAndroidBitmap()
        val maxW = 360
        val scale = if (src.width > maxW) maxW.toFloat() / src.width.toFloat() else 1f
        val targetW = (src.width * scale).roundToInt().coerceAtLeast(1)
        val targetH = (src.height * scale).roundToInt().coerceAtLeast(1)
        val scaled = if (scale < 0.99f) {
            Bitmap.createScaledBitmap(src, targetW, targetH, true)
        } else {
            src
        }
        val file = File(coversDir, "${sanitizeFileName(id)}.jpg")
        FileOutputStream(file).use { out ->
            scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
        }
        if (scaled !== src) scaled.recycle()
        file.absolutePath
    }.getOrNull()

    private fun sanitizeFileName(raw: String): String =
        raw.hashCode().toUInt().toString(16) + "_" + raw.replace(Regex("[^a-zA-Z0-9]"), "").take(16)

    private fun readUnlocked(): List<LibraryComicEntry> {
        if (!indexFile.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(indexFile.readText())
            val out = ArrayList<LibraryComicEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val dirName = o.optString("direction", ReadingDirection.LTR.name)
                val dir = runCatching { ReadingDirection.valueOf(dirName) }.getOrDefault(ReadingDirection.LTR)
                out.add(
                    LibraryComicEntry(
                        id = o.getString("id"),
                        uriString = o.getString("uri"),
                        title = o.getString("title"),
                        coverPath = o.optString("cover").takeIf { it.isNotEmpty() },
                        totalPages = o.optInt("totalPages", 1),
                        lastPage = o.optInt("lastPage", 0),
                        lastReadAt = o.optLong("lastReadAt", 0L),
                        direction = dir,
                        formatLabel = o.optString("format", "CBZ")
                    )
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun writeUnlocked(items: List<LibraryComicEntry>) {
        val arr = JSONArray()
        items.forEach { item ->
            arr.put(JSONObject().apply {
                put("id", item.id)
                put("uri", item.uriString)
                put("title", item.title)
                put("cover", item.coverPath ?: "")
                put("totalPages", item.totalPages)
                put("lastPage", item.lastPage)
                put("lastReadAt", item.lastReadAt)
                put("direction", item.direction.name)
                put("format", item.formatLabel)
            })
        }
        val tmp = File(indexFile.parentFile, "${indexFile.name}.tmp")
        tmp.writeText(arr.toString())
        if (!tmp.renameTo(indexFile)) {
            indexFile.writeText(arr.toString())
            tmp.delete()
        }
    }
}
