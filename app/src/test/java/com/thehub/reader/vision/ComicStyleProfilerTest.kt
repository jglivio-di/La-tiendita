package com.thehub.reader.vision

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.thehub.reader.model.ReadingDirection
import com.thehub.reader.viewmodel.ComicPageSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ComicStyleProfilerTest {

    private class FakeComicSource(
        private val pages: List<Bitmap>,
        override val defaultDirection: ReadingDirection = ReadingDirection.LTR
    ) : ComicPageSource {
        override val title: String = "Test Comic"
        override val pageCount: Int = pages.size
        override suspend fun loadPageBitmap(pageIndex: Int): ImageBitmap =
            pages[pageIndex].asImageBitmap()
        override suspend fun loadThumbnailBitmap(pageIndex: Int, maxSidePx: Int): ImageBitmap? =
            pages[pageIndex].asImageBitmap()
    }

    private fun makePage(
        w: Int,
        h: Int,
        bgColor: Int,
        inkColor: Int,
        accentColor: Int? = null
    ): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint()
        canvas.drawColor(bgColor)
        paint.color = inkColor
        canvas.drawRect(w * 0.1f, h * 0.1f, w * 0.9f, h * 0.45f, paint)
        if (accentColor != null) {
            paint.color = accentColor
            canvas.drawRect(w * 0.2f, h * 0.52f, w * 0.8f, h * 0.88f, paint)
        }
        return bmp
    }

    @Test
    fun `detecta manga B&N con calle blanca aunque la portada sea a color`() = runBlocking {
        val cover = makePage(200, 300, Color.WHITE, Color.BLACK, accentColor = Color.rgb(220, 40, 60))
        val p1 = makePage(200, 300, Color.WHITE, Color.BLACK)
        val p2 = makePage(200, 300, Color.rgb(245, 243, 238), Color.rgb(25, 25, 25))
        val p3 = makePage(200, 300, Color.WHITE, Color.DKGRAY)

        val profile = ComicStyleProfiler.profile(FakeComicSource(listOf(cover, p1, p2, p3), ReadingDirection.RTL))

        assertEquals(ComicColorMode.BW_INK, profile.colorMode)
        assertEquals(GutterTheme.WHITE_GUTTER, profile.gutterTheme)
        assertEquals(ComicPageFormat.STANDARD_PAGE, profile.pageFormat)
    }

    @Test
    fun `detecta comic a color con calle oscura`() = runBlocking {
        val cover = makePage(200, 300, Color.BLACK, Color.WHITE, accentColor = Color.BLUE)
        val p1 = makePage(200, 300, Color.rgb(18, 20, 26), Color.WHITE, accentColor = Color.rgb(230, 180, 30))
        val p2 = makePage(200, 300, Color.rgb(15, 15, 20), Color.LTGRAY, accentColor = Color.rgb(40, 160, 220))

        val profile = ComicStyleProfiler.profile(FakeComicSource(listOf(cover, p1, p2)))

        assertEquals(ComicColorMode.FULL_COLOR, profile.colorMode)
        assertEquals(GutterTheme.DARK_BLEED, profile.gutterTheme)
        assertEquals(ComicPageFormat.STANDARD_PAGE, profile.pageFormat)
    }

    @Test
    fun `detecta doble pagina y tira webtoon por relacion de aspecto`() = runBlocking {
        val spreadPage = makePage(420, 280, Color.WHITE, Color.BLACK)
        val spreadProfile = ComicStyleProfiler.profile(FakeComicSource(listOf(spreadPage, spreadPage)))
        assertEquals(ComicPageFormat.DOUBLE_SPREAD, spreadProfile.pageFormat)

        val webtoonPage = makePage(180, 600, Color.WHITE, Color.BLACK, accentColor = Color.MAGENTA)
        val webtoonProfile = ComicStyleProfiler.profile(FakeComicSource(listOf(webtoonPage, webtoonPage)))
        assertEquals(ComicPageFormat.WEBTOON_STRIP, webtoonProfile.pageFormat)
    }
}
