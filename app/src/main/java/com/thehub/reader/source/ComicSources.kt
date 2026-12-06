package com.thehub.reader.source

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import java.io.RandomAccessFile
import android.provider.OpenableColumns
import android.provider.DocumentsContract
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.github.junrar.Archive
import com.github.junrar.rarfile.FileHeader
import com.thehub.reader.model.ReadingDirection
import com.thehub.reader.render.HighResRegionCapableSource
import com.thehub.reader.viewmodel.ComicPageSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Lector unificado de .CBZ / .ZIP, .CBR / .RAR y .CB7 / .7Z locales (Storage Access Framework).
 * Detecta el formato real por firma mágica de bytes independientemente de la extensión del archivo
 * e implementa [HighResRegionCapableSource] para decodificar recortes en resolución nativa 1:1.
 */
class CbzComicPageSource private constructor(
    override val title: String,
    override val id: String,
    private val cacheFile: File,
    private val backend: ArchiveBackend,
    private val imageEntries: List<String>,
    override val defaultDirection: ReadingDirection
) : ComicPageSource, HighResRegionCapableSource {

    private sealed interface ArchiveBackend {
        fun readEntryBytes(name: String): ByteArray
        fun close()

        class ZipBackend(private val zip: ZipFile) : ArchiveBackend {
            override fun readEntryBytes(name: String): ByteArray {
                val entry = zip.getEntry(name) ?: throw IOException("Falta la entrada $name")
                return zip.getInputStream(entry).use { it.readBytes() }
            }
            override fun close() {
                runCatching { zip.close() }
            }
        }

        class RarBackend(private val rarFile: File) : ArchiveBackend {
            private val lock = Any()
            override fun readEntryBytes(name: String): ByteArray = synchronized(lock) {
                Archive(rarFile).use { archive ->
                    var header: FileHeader? = archive.nextFileHeader()
                    while (header != null) {
                        if (!header.isDirectory && header.fileName == name) {
                            val out = ByteArrayOutputStream()
                            archive.extractFile(header, out)
                            return@synchronized out.toByteArray()
                        }
                        header = archive.nextFileHeader()
                    }
                }
                throw IOException("Falta la entrada $name en el CBR")
            }
            override fun close() = Unit
        }

        /** .CBT (tar sin compresión): lectura directa por offsets, sin descomprimir nada. */
        class TarBackend(file: File, private val index: Map<String, Pair<Long, Long>>) : ArchiveBackend {
            private val raf = RandomAccessFile(file, "r")
            override fun readEntryBytes(name: String): ByteArray = synchronized(raf) {
                val (offset, size) = index[name] ?: throw IOException("Falta la entrada $name en el CBT")
                if (size > Int.MAX_VALUE) throw IOException("Entrada demasiado grande: $name")
                val buf = ByteArray(size.toInt())
                raf.seek(offset)
                raf.readFully(buf)
                buf
            }
            override fun close() {
                runCatching { raf.close() }
            }
        }

        class SevenZBackend(private val sevenZFile: File) : ArchiveBackend {
            private val lock = Any()
            override fun readEntryBytes(name: String): ByteArray = synchronized(lock) {
                SevenZFile.builder().setFile(sevenZFile).get().use { sz ->
                    var entry = sz.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory && entry.name == name) {
                            val bytes = ByteArray(entry.size.toInt())
                            var offset = 0
                            while (offset < bytes.size) {
                                val read = sz.read(bytes, offset, bytes.size - offset)
                                if (read <= 0) break
                                offset += read
                            }
                            return@synchronized bytes
                        }
                        entry = sz.nextEntry
                    }
                }
                throw IOException("Falta la entrada $name en el archivo 7Z/CB7")
            }
            override fun close() = Unit
        }
    }

    override val pageCount: Int
        get() = imageEntries.size.coerceAtLeast(1)

    override suspend fun readRawPageBytes(pageIndex: Int): ByteArray? =
        withContext(Dispatchers.IO) {
            val name = imageEntries.getOrNull(pageIndex) ?: return@withContext null
            runCatching { backend.readEntryBytes(name) }.getOrNull()
        }

    override suspend fun loadPageBitmap(pageIndex: Int): ImageBitmap =
        withContext(Dispatchers.IO) {
            val name = imageEntries.getOrNull(pageIndex)
                ?: throw IOException("El archivo no tiene páginas de imagen")
            val bytes = backend.readEntryBytes(name)

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                throw IOException("Imagen ilegible: $name")
            }

            var sample = 1
            while (bounds.outWidth / sample > MAX_SIDE_PX || bounds.outHeight / sample > MAX_SIDE_PX) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                ?: throw IOException("No se pudo decodificar $name")
            bmp.asImageBitmap()
        }

    override fun close() {
        backend.close()
        synchronized(liveFiles) { liveFiles.remove(cacheFile.name) }
    }

    companion object {
        private const val MAX_SIDE_PX = 3000
        private val IMAGE_EXT = listOf(".jpg", ".jpeg", ".png", ".webp")

        /** Copias en caché que siguen en uso (sobreviven a la rotación porque el ViewModel persiste). */
        private val liveFiles = mutableSetOf<String>()

        private fun isIgnoredEntry(rawPath: String): Boolean {
            val normalized = rawPath.replace('\\', '/')
            val fileName = normalized.substringAfterLast('/')
            val lower = normalized.lowercase()
            return normalized.startsWith("__MACOSX/") ||
                lower.contains("/__macosx/") ||
                fileName.startsWith(".")
        }

        private enum class ArchiveFormat { ZIP, RAR4, RAR5, SEVEN_Z, TAR, UNKNOWN }

        private fun detectArchiveFormat(file: File): ArchiveFormat {
            if (!file.exists() || file.length() < 8) return ArchiveFormat.UNKNOWN
            val header = ByteArray(8)
            file.inputStream().use { if (it.read(header) < 8) return ArchiveFormat.UNKNOWN }
            // ZIP / CBZ: PK (50 4B)
            if (header[0] == 0x50.toByte() && header[1] == 0x4B.toByte()) {
                return ArchiveFormat.ZIP
            }
            // 7Z / CB7: 37 7A BC AF 27 1C
            if (header[0] == 0x37.toByte() &&
                header[1] == 0x7A.toByte() &&
                header[2] == 0xBC.toByte() &&
                header[3] == 0xAF.toByte() &&
                header[4] == 0x27.toByte() &&
                header[5] == 0x1C.toByte()
            ) {
                return ArchiveFormat.SEVEN_Z
            }
            // RAR signature: 52 61 72 21 1A 07 ...
            if (header[0] == 0x52.toByte() &&
                header[1] == 0x61.toByte() &&
                header[2] == 0x72.toByte() &&
                header[3] == 0x21.toByte() &&
                header[4] == 0x1A.toByte() &&
                header[5] == 0x07.toByte()
            ) {
                return if (header[6] == 0x01.toByte() && header[7] == 0x00.toByte()) {
                    ArchiveFormat.RAR5
                } else {
                    ArchiveFormat.RAR4
                }
            }
            return ArchiveFormat.UNKNOWN
        }

        suspend fun open(context: Context, archiveUri: Uri, title: String): CbzComicPageSource =
            withContext(Dispatchers.IO) {
                val dir = File(context.cacheDir, "reader").apply { mkdirs() }
                // Caché liviana por archivo: la copia se identifica por (uri, tamaño, fecha) y se
                // reutiliza al reabrir el mismo cómic en vez de copiarlo otra vez.
                val (size, modified) = queryFileMeta(context, archiveUri)
                val cacheFile = File(dir, "comic_${cacheKey(archiveUri, size, modified)}.archive")
                val reusable = size > 0 && cacheFile.exists() && cacheFile.length() == size

                try {
                    if (reusable) {
                        cacheFile.setLastModified(System.currentTimeMillis())
                    } else {
                        val part = File(dir, cacheFile.name + ".part")
                        val input = context.contentResolver.openInputStream(archiveUri)
                            ?: throw IOException("No se pudo abrir el archivo")
                        input.use { src -> part.outputStream().use { dst -> src.copyTo(dst) } }
                        if (!part.renameTo(cacheFile)) {
                            part.copyTo(cacheFile, overwrite = true)
                            part.delete()
                        }
                    }
                    pruneCache(dir, keep = cacheFile.name)

                    when (detectFormatWithTar(cacheFile)) {
                        ArchiveFormat.ZIP -> openZip(cacheFile, archiveUri, title)
                        ArchiveFormat.SEVEN_Z -> openSevenZ(cacheFile, archiveUri, title)
                        ArchiveFormat.TAR -> openTar(cacheFile, archiveUri, title)
                        ArchiveFormat.RAR4 -> openRar(cacheFile, archiveUri, title)
                        ArchiveFormat.RAR5 -> throw IOException(
                            "Este .CBR está comprimido con RAR5 (no soportado por librerías puras Java en Android). " +
                                "Reempaquetalo como .CBZ (ZIP) o RAR4 para abrirlo."
                        )
                        ArchiveFormat.UNKNOWN -> {
                            runCatching { openZip(cacheFile, archiveUri, title) }
                                .recoverCatching { openRar(cacheFile, archiveUri, title) }
                                .getOrElse { openSevenZ(cacheFile, archiveUri, title) }
                        }
                    }
                } catch (t: Throwable) {
                    cacheFile.delete() // una copia dudosa no se reutiliza
                    throw t
                }
            }

        private fun queryFileMeta(context: Context, uri: Uri): Pair<Long, Long> {
            var size = -1L
            var modified = 0L
            runCatching {
                context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val si = c.getColumnIndex(OpenableColumns.SIZE)
                        if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                        val mi = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                        if (mi >= 0 && !c.isNull(mi)) modified = c.getLong(mi)
                    }
                }
            }
            return size to modified
        }

        private fun cacheKey(uri: Uri, size: Long, modified: Long) =
            "${uri.toString().hashCode().toUInt().toString(16)}_${size}_$modified"

        /** Conserva las 2 copias más recientes (más la actual y las abiertas); borra el resto. */
        private fun pruneCache(dir: File, keep: String) {
            val files = dir.listFiles() ?: return
            files.filter { it.name.endsWith(".part") && it.name != "$keep.part" }.forEach { it.delete() }
            val archives = files.filter { it.name.endsWith(".archive") }.sortedByDescending { it.lastModified() }
            synchronized(liveFiles) {
                archives.drop(2)
                    .filter { it.name != keep && it.name !in liveFiles }
                    .forEach { it.delete() }
            }
        }

        private fun detectFormatWithTar(file: File): ArchiveFormat {
            val format = detectArchiveFormat(file)
            return if (format == ArchiveFormat.UNKNOWN && isTar(file)) ArchiveFormat.TAR else format
        }

        /** tar POSIX/GNU: la cadena "ustar" está en el offset 257 del primer bloque. */
        private fun isTar(file: File): Boolean {
            if (file.length() < 512) return false
            val header = ByteArray(512)
            RandomAccessFile(file, "r").use { it.readFully(header) }
            return String(header, 257, 5, Charsets.ISO_8859_1) == "ustar"
        }

        private fun openTar(cacheFile: File, archiveUri: Uri, title: String): CbzComicPageSource {
            val index = scanTar(cacheFile)
            val images = ArrayList<String>()
            var comicInfoName: String? = null
            for (name in index.keys) {
                val fileName = name.substringAfterLast('/')
                val lower = name.lowercase()
                when {
                    fileName.equals("ComicInfo.xml", ignoreCase = true) -> comicInfoName = name
                    isIgnoredEntry(name) -> Unit
                    IMAGE_EXT.any { lower.endsWith(it) } -> images.add(name)
                }
            }
            if (images.isEmpty()) throw IOException("El archivo CBT no contiene imágenes (JPG/PNG/WEBP)")

            val backend = ArchiveBackend.TarBackend(cacheFile, index)
            val direction = comicInfoName?.let { parseComicInfoDirection(backend.readEntryBytes(it)) }
                ?: ReadingDirection.LTR

            synchronized(liveFiles) { liveFiles.add(cacheFile.name) }
            return CbzComicPageSource(
                title = title,
                id = archiveUri.toString(),
                cacheFile = cacheFile,
                backend = backend,
                imageEntries = images.sortedWith(NaturalOrderComparator),
                defaultDirection = direction
            )
        }

        /**
         * Índice nombre -> (offset, tamaño) recorriendo solo las cabeceras de 512 bytes.
         * Soporta nombres largos GNU ('L'), cabeceras PAX ('x') y el prefijo ustar.
         */
        private fun scanTar(file: File): Map<String, Pair<Long, Long>> {
            val result = LinkedHashMap<String, Pair<Long, Long>>()
            RandomAccessFile(file, "r").use { raf ->
                val total = raf.length()
                val header = ByteArray(512)
                var pos = 0L
                var longName: String? = null
                var paxPath: String? = null
                while (pos + 512 <= total) {
                    raf.seek(pos)
                    raf.readFully(header)
                    if (header.all { it == 0.toByte() }) break
                    val size = tarOctal(header, 124, 12)
                    val type = header[156].toInt().toChar()
                    val dataPos = pos + 512
                    when (type) {
                        'L' -> longName = tarReadString(raf, dataPos, size)
                        'x' -> paxPath = tarParsePaxPath(tarReadString(raf, dataPos, size))
                        '0', '\u0000', '7' -> {
                            val base = tarString(header, 0, 100)
                            val prefix = if (String(header, 257, 5, Charsets.ISO_8859_1) == "ustar") {
                                tarString(header, 345, 155)
                            } else ""
                            val name = longName ?: paxPath
                                ?: if (prefix.isNotEmpty()) "$prefix/$base" else base
                            result[name] = dataPos to size
                            longName = null
                            paxPath = null
                        }
                        else -> {
                            longName = null
                            paxPath = null
                        }
                    }
                    pos = dataPos + (size + 511) / 512 * 512
                }
            }
            return result
        }

        private fun tarString(buf: ByteArray, off: Int, len: Int): String {
            var end = off
            while (end < off + len && buf[end] != 0.toByte()) end++
            return String(buf, off, end - off, Charsets.UTF_8)
        }

        private fun tarOctal(buf: ByteArray, off: Int, len: Int): Long {
            val text = tarString(buf, off, len).trim()
            return if (text.isEmpty()) 0L else text.toLongOrNull(8) ?: 0L
        }

        private fun tarReadString(raf: RandomAccessFile, offset: Long, size: Long): String {
            val n = size.coerceIn(0L, 65536L).toInt()
            val buf = ByteArray(n)
            raf.seek(offset)
            raf.readFully(buf)
            return tarString(buf, 0, n)
        }

        /** Registros PAX: "<largo> clave=valor\n". Solo interesa "path". */
        private fun tarParsePaxPath(text: String): String? =
            text.lineSequence().firstNotNullOfOrNull { line ->
                val eq = line.indexOf("path=")
                if (eq >= 0) line.substring(eq + 5).trim().ifEmpty { null } else null
            }

        private fun openZip(cacheFile: File, archiveUri: Uri, title: String): CbzComicPageSource {
            val zip = ZipFile(cacheFile)
            val images = mutableListOf<String>()
            var comicInfo: ZipEntry? = null
            for (entry in zip.entries()) {
                if (entry.isDirectory) continue
                val name = entry.name
                val fileName = name.substringAfterLast('/')
                val lower = name.lowercase()
                when {
                    fileName.equals("ComicInfo.xml", ignoreCase = true) -> comicInfo = entry
                    isIgnoredEntry(name) -> Unit
                    IMAGE_EXT.any { lower.endsWith(it) } -> images.add(name)
                }
            }
            if (images.isEmpty()) {
                zip.close()
                throw IOException("El archivo CBZ no contiene imágenes (JPG/PNG/WEBP)")
            }

            val direction = comicInfo?.let { ci ->
                parseComicInfoDirection(zip.getInputStream(ci).use { it.readBytes() })
            } ?: ReadingDirection.LTR

            synchronized(liveFiles) { liveFiles.add(cacheFile.name) }
            return CbzComicPageSource(
                title = title,
                id = archiveUri.toString(),
                cacheFile = cacheFile,
                backend = ArchiveBackend.ZipBackend(zip),
                imageEntries = images.sortedWith(NaturalOrderComparator),
                defaultDirection = direction
            )
        }

        private fun openSevenZ(cacheFile: File, archiveUri: Uri, title: String): CbzComicPageSource {
            val images = mutableListOf<String>()
            var comicInfoBytes: ByteArray? = null
            SevenZFile.builder().setFile(cacheFile).get().use { sz ->
                var entry = sz.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        val name = entry.name
                        val normalized = name.replace('\\', '/')
                        val fileName = normalized.substringAfterLast('/')
                        val lower = normalized.lowercase()
                        when {
                            fileName.equals("ComicInfo.xml", ignoreCase = true) -> {
                                val bytes = ByteArray(entry.size.toInt())
                                var offset = 0
                                while (offset < bytes.size) {
                                    val read = sz.read(bytes, offset, bytes.size - offset)
                                    if (read <= 0) break
                                    offset += read
                                }
                                comicInfoBytes = bytes
                            }
                            isIgnoredEntry(normalized) -> Unit
                            IMAGE_EXT.any { lower.endsWith(it) } -> images.add(name)
                        }
                    }
                    entry = sz.nextEntry
                }
            }
            if (images.isEmpty()) {
                throw IOException("El archivo 7Z/CB7 no contiene imágenes (JPG/PNG/WEBP)")
            }

            val direction = comicInfoBytes?.let { parseComicInfoDirection(it) } ?: ReadingDirection.LTR

            synchronized(liveFiles) { liveFiles.add(cacheFile.name) }
            return CbzComicPageSource(
                title = title,
                id = archiveUri.toString(),
                cacheFile = cacheFile,
                backend = ArchiveBackend.SevenZBackend(cacheFile),
                imageEntries = images.sortedWith(NaturalOrderComparator),
                defaultDirection = direction
            )
        }

        private fun openRar(cacheFile: File, archiveUri: Uri, title: String): CbzComicPageSource {
            val images = mutableListOf<String>()
            var comicInfoBytes: ByteArray? = null
            try {
                Archive(cacheFile).use { archive ->
                    var header: FileHeader? = archive.nextFileHeader()
                    while (header != null) {
                        if (!header.isDirectory) {
                            val name = header.fileName
                            val normalized = name.replace('\\', '/')
                            val fileName = normalized.substringAfterLast('/')
                            val lower = normalized.lowercase()
                            when {
                                fileName.equals("ComicInfo.xml", ignoreCase = true) -> {
                                    val out = ByteArrayOutputStream()
                                    archive.extractFile(header, out)
                                    comicInfoBytes = out.toByteArray()
                                }
                                isIgnoredEntry(normalized) -> Unit
                                IMAGE_EXT.any { lower.endsWith(it) } -> images.add(name)
                            }
                        }
                        header = archive.nextFileHeader()
                    }
                }
            } catch (e: Exception) {
                val msg = e.message.orEmpty()
                val detail = if (msg.contains("rar5", ignoreCase = true) || msg.contains("v5", ignoreCase = true)) {
                    "este CBR usa compresión RAR5 (reempaquetalo como CBZ/ZIP o RAR4)"
                } else {
                    msg.ifBlank { "archivo RAR dañado o cifrado" }
                }
                throw IOException("No se pudo leer el CBR: $detail", e)
            }

            if (images.isEmpty()) {
                throw IOException("El archivo CBR no contiene imágenes (JPG/PNG/WEBP)")
            }

            val direction = comicInfoBytes?.let { parseComicInfoDirection(it) } ?: ReadingDirection.LTR

            synchronized(liveFiles) { liveFiles.add(cacheFile.name) }
            return CbzComicPageSource(
                title = title,
                id = archiveUri.toString(),
                cacheFile = cacheFile,
                backend = ArchiveBackend.RarBackend(cacheFile),
                imageEntries = images.sortedWith(NaturalOrderComparator),
                defaultDirection = direction
            )
        }

        private fun parseComicInfoDirection(xmlBytes: ByteArray): ReadingDirection =
            runCatching {
                val parser = XmlPullParserFactory.newInstance().newPullParser()
                parser.setInput(ByteArrayInputStream(xmlBytes), "UTF-8")
                var eventType = parser.eventType
                while (eventType != XmlPullParser.END_DOCUMENT) {
                    if (eventType == XmlPullParser.START_TAG &&
                        parser.name.equals("Manga", ignoreCase = true)
                    ) {
                        val value = parser.nextText().trim()
                        if (value.equals("Yes", true) || value.equals("YesAndRightToLeft", true)) {
                            return@runCatching ReadingDirection.RTL
                        }
                    }
                    eventType = parser.next()
                }
                ReadingDirection.LTR
            }.getOrDefault(ReadingDirection.LTR)
    }
}

/**
 * Fuente de demostración integrada en la maqueta con 3 páginas sintetizadas.
 */
class DemoSampleComicSource : ComicPageSource {
    override val title: String = "La Tiendita • Demo Interactiva"
    override val pageCount: Int = 3
    override val defaultDirection: ReadingDirection = ReadingDirection.LTR

    override suspend fun loadPageBitmap(pageIndex: Int): ImageBitmap {
        val w = 1080
        val h = 1620
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        when (pageIndex) {
            0 -> drawCoverPage(canvas, paint, w, h)
            1 -> drawMultiPanelComicPage(canvas, paint, w, h)
            else -> drawSplitBubblesTestPage(canvas, paint, w, h)
        }
        return bmp.asImageBitmap()
    }

    private fun drawCoverPage(canvas: Canvas, paint: Paint, w: Int, h: Int) {
        canvas.drawColor(Color.rgb(24, 28, 42))
        paint.color = Color.rgb(230, 57, 70)
        canvas.drawCircle(w * 0.5f, h * 0.48f, w * 0.34f, paint)

        paint.color = Color.rgb(255, 214, 10)
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = 110f
        paint.isFakeBoldText = true
        canvas.drawText("LA TIENDITA", w * 0.5f, h * 0.22f, paint)

        paint.color = Color.WHITE
        paint.textSize = 42f
        paint.isFakeBoldText = false
        canvas.drawText("PORTADA SIN DIÁLOGOS • TOCÁ PARA AVANZAR", w * 0.5f, h * 0.86f, paint)
        canvas.drawText("(O pellizcá con 2 dedos para zoom libre)", w * 0.5f, h * 0.91f, paint)
    }

    private fun drawMultiPanelComicPage(canvas: Canvas, paint: Paint, w: Int, h: Int) {
        canvas.drawColor(Color.WHITE)

        drawPanelBox(canvas, paint, 45f, 45f, w - 45f, 860f, Color.rgb(252, 232, 131))
        drawBubble(canvas, paint, 110f, 95f, 460f, 245f, "HUNTER ZOLOMON IS FINE.")

        val top2 = 900f
        val bot2 = h - 45f
        drawPanelBox(canvas, paint, 45f, top2, 370f, bot2, Color.rgb(186, 225, 255))
        drawBubble(canvas, paint, 75f, 935f, 340f, 1060f, "NO. THIS IS A TRICK.")
        drawBubble(canvas, paint, 125f, 1100f, 320f, 1210f, "WHY?")

        drawPanelBox(canvas, paint, 395f, top2, 685f, bot2, Color.rgb(255, 198, 198))
        drawBubble(canvas, paint, 440f, 955f, 650f, 1085f, "WE'RE FRIENDS!")

        drawPanelBox(canvas, paint, 710f, top2, w - 45f, bot2, Color.rgb(205, 242, 214))
        drawBubble(canvas, paint, 740f, 945f, 985f, 1085f, "AND THAT'S WHY--")
        drawBubble(canvas, paint, 755f, 1410f, 995f, 1525f, "WEREFRIENDS.")
    }

    private fun drawSplitBubblesTestPage(canvas: Canvas, paint: Paint, w: Int, h: Int) {
        canvas.drawColor(Color.WHITE)
        drawPanelBox(canvas, paint, 50f, 50f, w - 50f, 780f, Color.rgb(218, 212, 255))
        drawBubble(canvas, paint, 110f, 120f, 510f, 280f, "PRIMER GLOBO ADOSADO")
        drawBubble(canvas, paint, 530f, 140f, 960f, 310f, "SEGUNDO GLOBO ADOSADO")

        drawPanelBox(canvas, paint, 50f, 820f, w - 50f, h - 50f, Color.rgb(255, 228, 196))
        drawBubble(canvas, paint, 160f, 910f, 900f, 1140f, "ESTE GLOBO TIENE MÁS TEXTO PARA PROBAR EL AUTO-PLAY ADAPTATIVO SEGÚN PALABRAS.")
    }

    private fun drawPanelBox(
        canvas: Canvas,
        paint: Paint,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        fillColor: Int
    ) {
        paint.style = Paint.Style.FILL
        paint.color = fillColor
        canvas.drawRect(left, top, right, bottom, paint)

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 8f
        paint.color = Color.BLACK
        canvas.drawRect(left, top, right, bottom, paint)
    }

    private fun drawBubble(
        canvas: Canvas,
        paint: Paint,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        text: String
    ) {
        val rect = RectF(left, top, right, bottom)
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        canvas.drawOval(rect, paint)

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 5f
        paint.color = Color.BLACK
        canvas.drawOval(rect, paint)

        paint.style = Paint.Style.FILL
        paint.color = Color.BLACK
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = 26f
        paint.isFakeBoldText = true

        val words = text.split(" ")
        val lines = words.chunked(3).map { it.joinToString(" ") }
        val startY = rect.centerY() - ((lines.size - 1) * 16f)
        lines.forEachIndexed { idx, line ->
            canvas.drawText(line, rect.centerX(), startY + idx * 32f, paint)
        }
    }
}

private object NaturalOrderComparator : Comparator<String> {
    private val chunkRegex = Regex("""(\d+|\D+)""")
    override fun compare(a: String, b: String): Int {
        val chunksA = chunkRegex.findAll(a.lowercase()).map { it.value }.toList()
        val chunksB = chunkRegex.findAll(b.lowercase()).map { it.value }.toList()
        for (i in 0 until minOf(chunksA.size, chunksB.size)) {
            val ca = chunksA[i]
            val cb = chunksB[i]
            val numA = ca.toLongOrNull()
            val numB = cb.toLongOrNull()
            val cmp = if (numA != null && numB != null) {
                numA.compareTo(numB)
            } else {
                ca.compareTo(cb)
            }
            if (cmp != 0) return cmp
        }
        return chunksA.size.compareTo(chunksB.size)
    }
}
