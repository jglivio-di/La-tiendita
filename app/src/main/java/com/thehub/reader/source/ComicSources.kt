package com.thehub.reader.source

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.github.junrar.Archive
import com.github.junrar.rarfile.FileHeader
import com.thehub.reader.model.ReadingDirection
import com.thehub.reader.render.DirectHighResRegionCapableSource
import com.thehub.reader.render.HighResPatch
import com.thehub.reader.render.HighResRegionCapableSource
import com.thehub.reader.viewmodel.ComicPageSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.sf.sevenzipjbinding.ExtractAskMode
import net.sf.sevenzipjbinding.ExtractOperationResult
import net.sf.sevenzipjbinding.IArchiveExtractCallback
import net.sf.sevenzipjbinding.ISequentialOutStream
import net.sf.sevenzipjbinding.PropID
import net.sf.sevenzipjbinding.SevenZip
import net.sf.sevenzipjbinding.SevenZipException
import net.sf.sevenzipjbinding.impl.RandomAccessFileInStream
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Lector unificado de .CBZ / .ZIP, .CBR / .RAR (RAR4 y RAR5), .CB7 / .7Z y .PDF locales.
 * Detecta el formato real por firma mágica de bytes independientemente de la extensión del archivo.
 */
class CbzComicPageSource private constructor(
    override val title: String,
    override val id: String,
    override val fingerprint: String,
    override val formatLabel: String,
    private val cacheFile: File,
    private val extractDir: File?,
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

        class ExtractedDirBackend(private val rootDir: File) : ArchiveBackend {
            override fun readEntryBytes(name: String): ByteArray {
                val file = File(rootDir, name)
                if (!file.exists()) throw IOException("Falta la página $name")
                return file.readBytes()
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
        decodeEntryBitmap(pageIndex, MAX_SIDE_PX)

    override suspend fun loadThumbnailBitmap(pageIndex: Int, maxSidePx: Int): ImageBitmap? =
        runCatching { decodeEntryBitmap(pageIndex, maxSidePx) }.getOrNull()

    private suspend fun decodeEntryBitmap(pageIndex: Int, maxSidePx: Int): ImageBitmap =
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
            while (bounds.outWidth / sample > maxSidePx || bounds.outHeight / sample > maxSidePx) {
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
        runCatching { cacheFile.delete() }
        runCatching { extractDir?.deleteRecursively() }
        synchronized(liveFiles) {
            liveFiles.remove(cacheFile.name)
            extractDir?.let { liveFiles.remove(it.name) }
        }
    }

    companion object {
        /**
         * Lado máximo de la página base. Una página de 3000 px ocupa ~25 MB; con 3 páginas en caché más
         * parches HD y texturas de GPU eso agota el heap en equipos de 192-256 MB. El detalle fino lo da
         * HighResRegionRenderer (decodifica la región 1:1), así que la base puede ser más liviana.
         */
        private val MAX_SIDE_PX: Int by lazy {
            val heapMb = (Runtime.getRuntime().maxMemory() / (1024 * 1024)).toInt()
            when {
                heapMb <= 192 -> 1800
                heapMb <= 320 -> 2200
                else -> 2600
            }
        }
        private val IMAGE_EXT = listOf(".jpg", ".jpeg", ".png", ".webp")
        internal val liveFiles = mutableSetOf<String>()

        private fun isIgnoredEntry(rawPath: String): Boolean {
            val normalized = rawPath.replace('\\', '/')
            val fileName = normalized.substringAfterLast('/')
            val lower = normalized.lowercase()
            return normalized.startsWith("__MACOSX/") ||
                lower.contains("/__macosx/") ||
                fileName.startsWith(".")
        }

        private enum class ArchiveFormat { ZIP, RAR4, RAR5, SEVEN_Z, PDF, UNKNOWN }

        private fun detectArchiveFormat(file: File): ArchiveFormat {
            if (!file.exists() || file.length() < 8) return ArchiveFormat.UNKNOWN
            val header = ByteArray(8)
            file.inputStream().use { if (it.read(header) < 8) return ArchiveFormat.UNKNOWN }
            // PDF: %PDF- (25 50 44 46 2D)
            if (header[0] == 0x25.toByte() &&
                header[1] == 0x50.toByte() &&
                header[2] == 0x44.toByte() &&
                header[3] == 0x46.toByte() &&
                header[4] == 0x2D.toByte()
            ) {
                return ArchiveFormat.PDF
            }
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

        suspend fun open(
            context: Context,
            archiveUri: Uri,
            title: String,
            onProgress: ((String) -> Unit)? = null
        ): ComicPageSource = withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "reader").apply { mkdirs() }
            synchronized(liveFiles) {
                dir.listFiles()?.filter { it.name !in liveFiles }?.forEach { it.deleteRecursively() }
            }
            val stamp = System.nanoTime()
            val cacheFile = File(dir, "comic_$stamp.archive")

            try {
                onProgress?.invoke("Copiando archivo local...")
                val input = context.contentResolver.openInputStream(archiveUri)
                    ?: throw IOException("No se pudo abrir el archivo")
                input.use { src -> cacheFile.outputStream().use { dst -> src.copyTo(dst) } }

                val fingerprint = computeFastFingerprint(cacheFile)
                onProgress?.invoke("Indexando páginas...")

                when (detectArchiveFormat(cacheFile)) {
                    ArchiveFormat.PDF -> openPdf(cacheFile, archiveUri, title, fingerprint)
                    ArchiveFormat.ZIP -> openZip(cacheFile, archiveUri, title, fingerprint)
                    ArchiveFormat.SEVEN_Z -> openSevenZ(cacheFile, dir, stamp, archiveUri, title, fingerprint, onProgress)
                    ArchiveFormat.RAR4 -> openRar4OrFallback(cacheFile, dir, stamp, archiveUri, title, fingerprint, onProgress)
                    ArchiveFormat.RAR5 -> openRar5(cacheFile, dir, stamp, archiveUri, title, fingerprint, onProgress)
                    ArchiveFormat.UNKNOWN -> {
                        runCatching { openZip(cacheFile, archiveUri, title, fingerprint) }
                            .recoverCatching { openRar4OrFallback(cacheFile, dir, stamp, archiveUri, title, fingerprint, onProgress) }
                            .recoverCatching { openSevenZ(cacheFile, dir, stamp, archiveUri, title, fingerprint, onProgress) }
                            .getOrElse { openPdf(cacheFile, archiveUri, title, fingerprint) }
                    }
                }
            } catch (t: Throwable) {
                cacheFile.delete()
                throw t
            }
        }

        private fun openPdf(
            cacheFile: File,
            archiveUri: Uri,
            title: String,
            fingerprint: String
        ): ComicPageSource {
            val pfd = ParcelFileDescriptor.open(cacheFile, ParcelFileDescriptor.MODE_READ_ONLY)
            val renderer = try {
                PdfRenderer(pfd)
            } catch (e: Exception) {
                runCatching { pfd.close() }
                throw IOException("El archivo PDF está dañado o protegido con contraseña", e)
            }
            if (renderer.pageCount <= 0) {
                renderer.close()
                pfd.close()
                throw IOException("El documento PDF no tiene páginas")
            }
            synchronized(liveFiles) { liveFiles.add(cacheFile.name) }
            return PdfComicPageSource(
                title = title,
                id = archiveUri.toString(),
                fingerprint = fingerprint,
                cacheFile = cacheFile,
                pfd = pfd,
                renderer = renderer
            )
        }

        private fun openZip(
            cacheFile: File,
            archiveUri: Uri,
            title: String,
            fingerprint: String
        ): CbzComicPageSource {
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
                fingerprint = fingerprint,
                formatLabel = "CBZ",
                cacheFile = cacheFile,
                extractDir = null,
                backend = ArchiveBackend.ZipBackend(zip),
                imageEntries = images.sortedWith(NaturalOrderComparator),
                defaultDirection = direction
            )
        }

        /**
         * Descomprime el archivo .7z/.cb7 en una sola pasada secuencial a disco para que
         * la navegación y el lookahead de páginas sean O(1) en lugar de reescanear en cada página.
         */
        private fun openSevenZ(
            cacheFile: File,
            parentDir: File,
            stamp: Long,
            archiveUri: Uri,
            title: String,
            fingerprint: String,
            onProgress: ((String) -> Unit)?
        ): CbzComicPageSource {
            val extractDir = File(parentDir, "extract_7z_$stamp").apply { mkdirs() }
            val images = mutableListOf<String>()
            var comicInfoBytes: ByteArray? = null
            val buffer = ByteArray(16 * 1024)

            try {
                onProgress?.invoke("Extrayendo archivo CB7...")
                SevenZFile.builder().setFile(cacheFile).get().use { sz ->
                    var entry = sz.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory) {
                            val rawName = entry.name
                            val normalized = rawName.replace('\\', '/')
                            val fileName = normalized.substringAfterLast('/')
                            val lower = normalized.lowercase()
                            when {
                                fileName.equals("ComicInfo.xml", ignoreCase = true) -> {
                                    val out = ByteArrayOutputStream()
                                    while (true) {
                                        val read = sz.read(buffer)
                                        if (read <= 0) break
                                        out.write(buffer, 0, read)
                                    }
                                    comicInfoBytes = out.toByteArray()
                                }
                                isIgnoredEntry(normalized) -> Unit
                                IMAGE_EXT.any { lower.endsWith(it) } -> {
                                    val safeRel = sanitizeRelativePath(normalized, images.size)
                                    val dst = File(extractDir, safeRel)
                                    dst.parentFile?.mkdirs()
                                    FileOutputStream(dst).use { fos ->
                                        while (true) {
                                            val read = sz.read(buffer)
                                            if (read <= 0) break
                                            fos.write(buffer, 0, read)
                                        }
                                    }
                                    images.add(safeRel)
                                }
                            }
                        }
                        entry = sz.nextEntry
                    }
                }
            } catch (e: Exception) {
                extractDir.deleteRecursively()
                throw IOException("No se pudo leer el archivo 7Z/CB7: ${e.message ?: "error"}", e)
            }

            if (images.isEmpty()) {
                extractDir.deleteRecursively()
                throw IOException("El archivo 7Z/CB7 no contiene imágenes (JPG/PNG/WEBP)")
            }

            val direction = comicInfoBytes?.let { parseComicInfoDirection(it) } ?: ReadingDirection.LTR
            synchronized(liveFiles) {
                liveFiles.add(cacheFile.name)
                liveFiles.add(extractDir.name)
            }
            return CbzComicPageSource(
                title = title,
                id = archiveUri.toString(),
                fingerprint = fingerprint,
                formatLabel = "CB7",
                cacheFile = cacheFile,
                extractDir = extractDir,
                backend = ArchiveBackend.ExtractedDirBackend(extractDir),
                imageEntries = images.sortedWith(NaturalOrderComparator),
                defaultDirection = direction
            )
        }

        private fun openRar4OrFallback(
            cacheFile: File,
            parentDir: File,
            stamp: Long,
            archiveUri: Uri,
            title: String,
            fingerprint: String,
            onProgress: ((String) -> Unit)?
        ): CbzComicPageSource {
            return runCatching {
                openRar4(cacheFile, archiveUri, title, fingerprint)
            }.getOrElse {
                openRar5(cacheFile, parentDir, stamp, archiveUri, title, fingerprint, onProgress)
            }
        }

        private fun openRar4(
            cacheFile: File,
            archiveUri: Uri,
            title: String,
            fingerprint: String
        ): CbzComicPageSource {
            val images = mutableListOf<String>()
            var comicInfoBytes: ByteArray? = null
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

            if (images.isEmpty()) {
                throw IOException("El archivo CBR no contiene imágenes (JPG/PNG/WEBP)")
            }

            val direction = comicInfoBytes?.let { parseComicInfoDirection(it) } ?: ReadingDirection.LTR
            synchronized(liveFiles) { liveFiles.add(cacheFile.name) }
            return CbzComicPageSource(
                title = title,
                id = archiveUri.toString(),
                fingerprint = fingerprint,
                formatLabel = "CBR",
                cacheFile = cacheFile,
                extractDir = null,
                backend = ArchiveBackend.RarBackend(cacheFile),
                imageEntries = images.sortedWith(NaturalOrderComparator),
                defaultDirection = direction
            )
        }

        private fun openRar5(
            cacheFile: File,
            parentDir: File,
            stamp: Long,
            archiveUri: Uri,
            title: String,
            fingerprint: String,
            onProgress: ((String) -> Unit)?
        ): CbzComicPageSource {
            val extractDir = File(parentDir, "extract_rar5_$stamp").apply { mkdirs() }
            val images = mutableListOf<String>()
            var comicInfoFile: File? = null

            try {
                onProgress?.invoke("Extrayendo archivo CBR (RAR5)...")
                RandomAccessFile(cacheFile, "r").use { raf ->
                    SevenZip.openInArchive(null, RandomAccessFileInStream(raf)).use { inArchive ->
                        var currentOut: FileOutputStream? = null
                        val callback = object : IArchiveExtractCallback {
                            override fun prepareOperation(extractAskMode: ExtractAskMode) = Unit
                            override fun setTotal(total: Long) = Unit
                            override fun setCompleted(complete: Long) = Unit

                            override fun getStream(
                                index: Int,
                                extractAskMode: ExtractAskMode
                            ): ISequentialOutStream? {
                                runCatching { currentOut?.close() }
                                currentOut = null
                                if (extractAskMode != ExtractAskMode.EXTRACT) return null

                                val isFolder = inArchive.getProperty(index, PropID.IS_FOLDER) as? Boolean ?: false
                                if (isFolder) return null

                                val isEncrypted = inArchive.getProperty(index, PropID.ENCRYPTED) as? Boolean ?: false
                                if (isEncrypted) throw SevenZipException("PASSWORD_REQUIRED")

                                val rawPath = (inArchive.getProperty(index, PropID.PATH) as? String) ?: "page_$index"
                                val normalized = rawPath.replace('\\', '/')
                                val fileName = normalized.substringAfterLast('/')
                                val lower = normalized.lowercase()

                                val relPath = when {
                                    fileName.equals("ComicInfo.xml", ignoreCase = true) -> "ComicInfo.xml"
                                    !isIgnoredEntry(normalized) && IMAGE_EXT.any { lower.endsWith(it) } ->
                                        sanitizeRelativePath(normalized, index)
                                    else -> return null
                                }

                                val dst = File(extractDir, relPath)
                                dst.parentFile?.mkdirs()
                                val fos = FileOutputStream(dst)
                                currentOut = fos
                                if (relPath == "ComicInfo.xml") {
                                    comicInfoFile = dst
                                } else {
                                    images.add(relPath)
                                }
                                return ISequentialOutStream { data ->
                                    fos.write(data)
                                    data.size
                                }
                            }

                            override fun setOperationResult(extractOperationResult: ExtractOperationResult) {
                                runCatching { currentOut?.close() }
                                currentOut = null
                                if (extractOperationResult == ExtractOperationResult.WRONG_PASSWORD) {
                                    throw SevenZipException("PASSWORD_REQUIRED")
                                }
                            }
                        }

                        try {
                            inArchive.extract(null, false, callback)
                        } finally {
                            runCatching { currentOut?.close() }
                        }
                    }
                }

                if (images.isEmpty()) {
                    extractDir.deleteRecursively()
                    throw IOException("El archivo CBR no contiene imágenes (JPG/PNG/WEBP)")
                }

                val direction = comicInfoFile?.takeIf { it.exists() }?.let {
                    parseComicInfoDirection(it.readBytes())
                } ?: ReadingDirection.LTR

                synchronized(liveFiles) {
                    liveFiles.add(cacheFile.name)
                    liveFiles.add(extractDir.name)
                }
                return CbzComicPageSource(
                    title = title,
                    id = archiveUri.toString(),
                    fingerprint = fingerprint,
                    formatLabel = "CBR5",
                    cacheFile = cacheFile,
                    extractDir = extractDir,
                    backend = ArchiveBackend.ExtractedDirBackend(extractDir),
                    imageEntries = images.sortedWith(NaturalOrderComparator),
                    defaultDirection = direction
                )
            } catch (e: Exception) {
                extractDir.deleteRecursively()
                val msg = e.message.orEmpty()
                if (msg.contains("PASSWORD_REQUIRED") || msg.contains("password", ignoreCase = true)) {
                    throw IOException("Este archivo .CBR (RAR5) está protegido con contraseña.", e)
                }
                throw IOException("No se pudo abrir el CBR (RAR5): ${msg.ifBlank { "error" }}", e)
            }
        }

        private fun sanitizeRelativePath(normalized: String, index: Int): String {
            val clean = normalized.trimStart('/')
                .split('/')
                .filter { it.isNotEmpty() && it != "." && it != ".." }
                .joinToString("/")
            return if (clean.isEmpty()) "page_$index.img" else clean
        }

        private fun computeFastFingerprint(file: File): String = runCatching {
            val len = file.length()
            val md = MessageDigest.getInstance("SHA-256")
            md.update(len.toString().toByteArray())
            val chunk = ByteArray(64 * 1024)
            RandomAccessFile(file, "r").use { raf ->
                val headRead = raf.read(chunk)
                if (headRead > 0) md.update(chunk, 0, headRead)
                if (len > chunk.size) {
                    raf.seek(max(0L, len - chunk.size))
                    val tailRead = raf.read(chunk)
                    if (tailRead > 0) md.update(chunk, 0, tailRead)
                }
            }
            md.digest().joinToString("") { "%02x".format(it) }.take(24)
        }.getOrDefault("${file.length()}_${file.name}")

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
 * Fuente nativa de documentos PDF mediante `android.graphics.pdf.PdfRenderer` (offline, vectorial).
 * Implementa [DirectHighResRegionCapableSource] para renderizar viñetas y globos a nitidez vectorial
 * exacta sin pixelación.
 */
class PdfComicPageSource(
    override val title: String,
    override val id: String,
    override val fingerprint: String,
    private val cacheFile: File,
    private val pfd: ParcelFileDescriptor,
    private val renderer: PdfRenderer
) : ComicPageSource, DirectHighResRegionCapableSource {

    override val formatLabel: String = "PDF"
    override val pageCount: Int = renderer.pageCount.coerceAtLeast(1)
    override val defaultDirection: ReadingDirection = ReadingDirection.LTR
    private val lock = Any()

    override suspend fun loadPageBitmap(pageIndex: Int): ImageBitmap =
        renderPageScaled(pageIndex, maxSidePx = 2000)

    override suspend fun loadThumbnailBitmap(pageIndex: Int, maxSidePx: Int): ImageBitmap? =
        runCatching { renderPageScaled(pageIndex, maxSidePx) }.getOrNull()

    private suspend fun renderPageScaled(pageIndex: Int, maxSidePx: Int): ImageBitmap =
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                renderer.openPage(pageIndex.coerceIn(0, pageCount - 1)).use { page ->
                    val scale = min(
                        maxSidePx.toFloat() / page.width.coerceAtLeast(1),
                        maxSidePx.toFloat() / page.height.coerceAtLeast(1)
                    ).coerceIn(0.3f, 3.0f)
                    val w = (page.width * scale).roundToInt().coerceAtLeast(1)
                    val h = (page.height * scale).roundToInt().coerceAtLeast(1)
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    bmp.eraseColor(Color.WHITE)
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bmp.asImageBitmap()
                }
            }
        }

    override suspend fun renderDirectRegion(
        pageIndex: Int,
        normalizedRect: Rect,
        targetWidthPx: Int,
        targetHeightPx: Int
    ): HighResPatch? = withContext(Dispatchers.IO) {
        synchronized(lock) {
            runCatching {
                renderer.openPage(pageIndex.coerceIn(0, pageCount - 1)).use { page ->
                    val pw = page.width.toFloat().coerceAtLeast(1f)
                    val ph = page.height.toFloat().coerceAtLeast(1f)
                    val regionW = (normalizedRect.width * pw).coerceAtLeast(1f)
                    val regionH = (normalizedRect.height * ph).coerceAtLeast(1f)

                    val scale = min(
                        targetWidthPx.toFloat() / regionW,
                        targetHeightPx.toFloat() / regionH
                    ).coerceIn(1f, 6f)

                    val outW = (regionW * scale).roundToInt().coerceIn(32, 2600)
                    val outH = (regionH * scale).roundToInt().coerceIn(32, 2600)
                    val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                    bmp.eraseColor(Color.WHITE)

                    val matrix = Matrix().apply {
                        postTranslate(-normalizedRect.left * pw, -normalizedRect.top * ph)
                        postScale(outW / regionW, outH / regionH)
                    }
                    page.render(bmp, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    HighResPatch(
                        pageIndex = pageIndex,
                        normalizedRect = normalizedRect,
                        bitmap = bmp.asImageBitmap()
                    )
                }
            }.getOrNull()
        }
    }

    override fun close() {
        synchronized(lock) {
            runCatching { renderer.close() }
            runCatching { pfd.close() }
        }
        runCatching { cacheFile.delete() }
        synchronized(CbzComicPageSource.liveFiles) {
            CbzComicPageSource.liveFiles.remove(cacheFile.name)
        }
    }
}

/**
 * Fuente de demostración integrada en la maqueta con 3 páginas sintetizadas.
 */
class DemoSampleComicSource : ComicPageSource {
    override val title: String = "La Tiendita • Demo Interactiva"
    override val id: String = "demo_la_tiendita_v1"
    override val fingerprint: String = "demo_la_tiendita_v1"
    override val formatLabel: String = "DEMO"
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
        canvas.drawCircle(w * 0.5f, h * 0.50f, w * 0.34f, paint)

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
