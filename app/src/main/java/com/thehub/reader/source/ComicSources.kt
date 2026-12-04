package com.thehub.reader.source

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.thehub.reader.model.ReadingDirection
import com.thehub.reader.viewmodel.ComicPageSource
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Lector de .CBZ / .ZIP locales (Storage Access Framework).
 *
 * Cambios respecto a la maqueta:
 *  - El archivo se copia UNA vez a la caché de la app y se abre con ZipFile (acceso aleatorio),
 *    en vez de re-escanear el zip completo en cada página.
 *  - Se crea con [open] (suspend, hilo IO): nunca bloquea el hilo principal.
 *  - Se ignoran __MACOSX/, archivos ocultos (._*, .DS_Store) y se exige que sea imagen.
 *  - Las páginas se decodifican con inSampleSize para no pasar de [MAX_SIDE_PX] (evita OOM
 *    y "Canvas: trying to draw too large bitmap").
 *  - Ya no hay fallback silencioso a la demo: si algo falla se lanza una excepción
 *    y el ViewModel muestra el error.
 */
class CbzComicPageSource private constructor(
    override val title: String,
    override val id: String,
    private val cacheFile: File,
    private val zip: ZipFile,
    private val imageEntries: List<String>,
    override val defaultDirection: ReadingDirection
) : ComicPageSource {

    override val pageCount: Int
        get() = imageEntries.size.coerceAtLeast(1)

    override suspend fun loadPageBitmap(pageIndex: Int): ImageBitmap =
        withContext(Dispatchers.IO) {
            val name = imageEntries.getOrNull(pageIndex)
                ?: throw IOException("El archivo no tiene páginas de imagen")
            val entry = zip.getEntry(name) ?: throw IOException("Falta la entrada $name")
            val bytes = zip.getInputStream(entry).use { it.readBytes() }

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
        runCatching { zip.close() }
        runCatching { cacheFile.delete() }
        synchronized(liveFiles) { liveFiles.remove(cacheFile.name) }
    }

    companion object {
        private const val MAX_SIDE_PX = 3000
        private val IMAGE_EXT = listOf(".jpg", ".jpeg", ".png", ".webp")

        /** Copias en caché que siguen en uso (sobreviven a la rotación porque el ViewModel persiste). */
        private val liveFiles = mutableSetOf<String>()

        suspend fun open(context: Context, archiveUri: Uri, title: String): CbzComicPageSource =
            withContext(Dispatchers.IO) {
                val dir = File(context.cacheDir, "reader").apply { mkdirs() }
                // Limpia restos de sesiones anteriores (menos las copias aún abiertas)
                synchronized(liveFiles) {
                    dir.listFiles()?.filter { it.name !in liveFiles }?.forEach { it.delete() }
                }
                val cacheFile = File(dir, "comic_${System.nanoTime()}.cbz")

                try {
                    val input = context.contentResolver.openInputStream(archiveUri)
                        ?: throw IOException("No se pudo abrir el archivo")
                    input.use { src -> cacheFile.outputStream().use { dst -> src.copyTo(dst) } }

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
                            name.startsWith("__MACOSX/") || lower.contains("/__macosx/") -> Unit
                            fileName.startsWith(".") -> Unit
                            IMAGE_EXT.any { lower.endsWith(it) } -> images.add(name)
                        }
                    }
                    if (images.isEmpty()) {
                        zip.close()
                        throw IOException("El archivo no contiene imágenes (JPG/PNG/WEBP)")
                    }

                    val direction = comicInfo?.let { ci ->
                        parseComicInfoDirection(zip.getInputStream(ci).use { it.readBytes() })
                    } ?: ReadingDirection.LTR

                    synchronized(liveFiles) { liveFiles.add(cacheFile.name) }
                    CbzComicPageSource(
                        title = title,
                        id = archiveUri.toString(),
                        cacheFile = cacheFile,
                        zip = zip,
                        imageEntries = images.sortedWith(NaturalOrderComparator),
                        defaultDirection = direction
                    )
                } catch (t: Throwable) {
                    cacheFile.delete()
                    throw t
                }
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
 * Fuente de demostración integrada en la maqueta con 3 páginas sintetizadas:
 * - Página 0: Portada sin diálogos (un tap salta directo a la Página 1; pellizco libre habilitado).
 * - Página 1: Composición estilo cómic con viñeta superior + 3 viñetas inferiores y globos de diálogo.
 * - Página 2: Viñeta con dos globos pegados para probar la separación y el micro-zoom contorneado.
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

        // Viñeta superior grande
        drawPanelBox(canvas, paint, 45f, 45f, w - 45f, 860f, Color.rgb(252, 232, 131))
        drawBubble(canvas, paint, 110f, 95f, 460f, 245f, "HUNTER ZOLOMON IS FINE.")

        // 3 viñetas inferiores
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
    private val chunkRegex = Regex("(\\d+|\\D+)")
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
