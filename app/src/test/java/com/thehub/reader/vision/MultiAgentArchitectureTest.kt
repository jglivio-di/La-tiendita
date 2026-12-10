package com.thehub.reader.vision

import android.graphics.Bitmap
import androidx.compose.ui.geometry.Rect
import com.thehub.reader.model.DetectedBubble
import com.thehub.reader.model.DetectedPanel
import com.thehub.reader.model.RawPoint
import com.thehub.reader.model.ReadingDirection
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiAgentArchitectureTest {

    private fun box(l: Float, t: Float, r: Float, b: Float) = Rect(l, t, r, b)
    private fun poly(r: Rect) = listOf(
        RawPoint(r.left, r.top),
        RawPoint(r.right, r.top),
        RawPoint(r.right, r.bottom),
        RawPoint(r.left, r.bottom)
    )

    @Test
    fun corroboratorCannotSpawnSoloPanelsInColorLtr() = runBlocking {
        val proposer = object : ComicObjectDetector {
            override suspend fun detectObjects(bitmap: Bitmap) = listOf(
                RawObjectDetection("panel", 0.80f, box(0.05f, 0.05f, 0.95f, 0.45f))
            )
        }
        val corroborator = object : ComicObjectDetector {
            override suspend fun detectObjects(bitmap: Bitmap) = listOf(
                RawObjectDetection("panel", 0.85f, box(0.05f, 0.05f, 0.95f, 0.45f)),
                RawObjectDetection("panel", 0.92f, box(0.10f, 0.55f, 0.90f, 0.90f))
            )
        }

        val ensemble = EnsembleComicObjectDetector(
            entries = listOf(
                EnsembleComicObjectDetector.ModelEntry("panel_v1", proposer, setOf("panel")),
                EnsembleComicObjectDetector.ModelEntry("manga_panel_yolo26n", corroborator, setOf("panel"))
            )
        )
        ensemble.activeDirection = ReadingDirection.LTR
        ensemble.activeVisualProfile = ComicVisualProfile(colorMode = ComicColorMode.FULL_COLOR)

        val dummy = Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888)
        val out = ensemble.detectObjects(dummy)

        assertEquals(1, out.size)
        assertTrue(out.first().confidence > 0.80f)
    }

    @Test
    fun crossAgentValidatorPrunesHeaderAndAnchorsOrphanBubble() {
        val headerNoise = DetectedPanel(1, box(0.10f, 0.02f, 0.90f, 0.11f), poly(box(0.10f, 0.02f, 0.90f, 0.11f)))
        val mainPanel = DetectedPanel(2, box(0.08f, 0.18f, 0.92f, 0.72f), poly(box(0.08f, 0.18f, 0.92f, 0.72f)))

        val orphanBubble = DetectedBubble(
            id = 1,
            bounds = box(0.25f, 0.74f, 0.65f, 0.83f),
            polygon = poly(box(0.25f, 0.74f, 0.65f, 0.83f)),
            ocrText = "¡Cuidado!",
            confidence = 0.88f
        )

        val validated = CrossAgentValidator.validate(
            panels = listOf(headerNoise, mainPanel),
            panelConfidences = listOf(0.58f, 0.86f),
            bubbles = listOf(orphanBubble),
            visualProfile = ComicVisualProfile(colorMode = ComicColorMode.FULL_COLOR),
            isRtl = false
        )

        assertEquals(1, validated.size)
        assertTrue(validated.first().bounds.bottom >= 0.83f)
    }

    @Test
    fun webtoonProfileNeverSplitsWidePanelsHorizontally() {
        val wideStripPanel = DetectedPanel(1, box(0.04f, 0.10f, 0.96f, 0.85f), poly(box(0.04f, 0.10f, 0.96f, 0.85f)))
        val layout = ReadingOrderSorter.sortPage(
            rawPanels = listOf(wideStripPanel),
            rawBubbles = emptyList(),
            direction = ReadingDirection.LTR,
            pageAspectRatio = 1.45f,
            visualProfile = ComicVisualProfile(pageFormat = ComicPageFormat.WEBTOON_STRIP)
        )
        assertEquals(1, layout.panels.size)
    }
}
