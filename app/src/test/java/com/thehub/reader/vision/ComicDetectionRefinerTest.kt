package com.thehub.reader.vision

import android.graphics.RectF
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// RectF de Android es un stub en la JVM: Robolectric aporta la implementación real
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ComicDetectionRefinerTest {

    @Test
    fun `promotes square inner caption labeled as panel to bubble`() {
        val outerPanel = DetectionBox(RectF(50f, 50f, 550f, 550f), "panel", 0.92f)
        val squareCaption = DetectionBox(RectF(70f, 70f, 220f, 170f), "panel", 0.61f)

        val result = ComicDetectionRefiner.refine(
            wbfDetections = listOf(outerPanel, squareCaption),
            pageWidth = 1000f,
            pageHeight = 1400f,
            isRtl = true
        )

        assertEquals(1, result.panels.size)
        assertEquals(1, result.bubbles.size)
        assertEquals("bubble", result.bubbles.first().label)
    }

    @Test
    fun `expands partial panel to include nearby orphan bubble without invading neighbor`() {
        val drawingOnlyPanel = DetectionBox(RectF(50f, 50f, 400f, 450f), "panel", 0.90f)
        val orphanBubble = DetectionBox(RectF(430f, 80f, 560f, 230f), "bubble", 0.85f)
        val rightNeighborPanel = DetectionBox(RectF(620f, 50f, 950f, 450f), "panel", 0.91f)

        val result = ComicDetectionRefiner.refine(
            wbfDetections = listOf(drawingOnlyPanel, orphanBubble, rightNeighborPanel),
            pageWidth = 1000f,
            pageHeight = 1400f,
            isRtl = true
        )

        assertEquals(2, result.panels.size)
        val expandedLeft = result.panels.minBy { it.rect.left }
        assertTrue(expandedLeft.rect.right >= orphanBubble.rect.right)
        assertTrue(expandedLeft.rect.right < rightNeighborPanel.rect.left)
    }

    @Test
    fun `merges fragmented panels split without gutter when one side has no bubbles`() {
        val leftHalf = DetectionBox(RectF(50f, 100f, 490f, 500f), "panel", 0.88f)
        val rightEmptyHalf = DetectionBox(RectF(495f, 100f, 950f, 500f), "panel", 0.78f)
        val bubbleInLeft = DetectionBox(RectF(100f, 130f, 260f, 260f), "bubble", 0.90f)

        val result = ComicDetectionRefiner.refine(
            wbfDetections = listOf(leftHalf, rightEmptyHalf, bubbleInLeft),
            pageWidth = 1000f,
            pageHeight = 1400f,
            isRtl = true
        )

        assertEquals(1, result.panels.size)
        assertEquals(50f, result.panels.first().rect.left, 0.1f)
        assertEquals(950f, result.panels.first().rect.right, 0.1f)
    }

    @Test
    fun `rescues short thought bubble inside silent panel`() {
        val silentPanel = DetectionBox(RectF(50f, 50f, 500f, 500f), "panel", 0.90f)
        val lowConfThought = DetectionBox(RectF(100f, 80f, 210f, 160f), "bubble", 0.31f)

        val base = RefinedPageDetections(panels = listOf(silentPanel), bubbles = emptyList())
        val rescued = SilentPanelBubbleRescuer.rescueBlocking(
            refined = base,
            rawPreFilterDetections = listOf(silentPanel, lowConfThought),
            runOcrOnCrop = { "¿Qué?" }
        )

        assertEquals(1, rescued.bubbles.size)
        assertEquals(0.31f, rescued.bubbles.first().score, 0.001f)
    }
}
