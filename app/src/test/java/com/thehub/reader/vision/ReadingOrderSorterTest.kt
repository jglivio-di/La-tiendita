package com.thehub.reader.vision

import androidx.compose.ui.geometry.Rect
import com.thehub.reader.model.DetectedBubble
import com.thehub.reader.model.DetectedPanel
import com.thehub.reader.model.RawPoint
import com.thehub.reader.model.ReadingDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tests puros (Rect de Compose es Kotlin puro: corren en la JVM sin Robolectric). */
class ReadingOrderSorterTest {

    private fun panel(id: Int, l: Float, t: Float, r: Float, b: Float) = DetectedPanel(
        id, Rect(l, t, r, b),
        listOf(RawPoint(l, t), RawPoint(r, t), RawPoint(r, b), RawPoint(l, b))
    )

    private fun bubble(id: Int, l: Float, t: Float, r: Float, b: Float) =
        DetectedBubble(id = id, bounds = Rect(l, t, r, b), polygon = emptyList(), ocrText = "x", confidence = 0.9f)

    @Test
    fun `manga RTL con viñeta alta a la derecha lee primero la alta`() {
        val panels = listOf(
            panel(1, 0.05f, 0.05f, 0.45f, 0.30f),
            panel(2, 0.05f, 0.33f, 0.45f, 0.60f),
            panel(3, 0.05f, 0.63f, 0.45f, 0.95f),
            panel(4, 0.50f, 0.05f, 0.95f, 0.95f)
        )
        val layout = ReadingOrderSorter.sortPage(panels, emptyList(), ReadingDirection.RTL)
        assertEquals(listOf(4, 1, 2, 3), layout.panels.map { it.id })
    }

    @Test
    fun `globo que cruza dos viñetas va a la que contiene mas area`() {
        val panels = listOf(
            panel(1, 0.05f, 0.05f, 0.48f, 0.5f),
            panel(2, 0.52f, 0.05f, 0.95f, 0.5f)
        )
        // 70% del globo cae en la viñeta 2
        val b = bubble(1, 0.40f, 0.10f, 0.67f, 0.25f)
        val layout = ReadingOrderSorter.sortPage(panels, listOf(b), ReadingDirection.LTR)
        assertTrue(layout.bubblesByPanel[2].orEmpty().isNotEmpty())
        assertTrue(layout.bubblesByPanel[1].orEmpty().isEmpty())
    }

    @Test
    fun `composicion conflictiva descarta solo el contenedor y conserva las sub-viñetas`() {
        val panels = listOf(
            panel(1, 0.0f, 0.0f, 1.0f, 1.0f),
            panel(2, 0.1f, 0.1f, 0.3f, 0.3f),
            panel(3, 0.4f, 0.1f, 0.6f, 0.3f),
            panel(4, 0.7f, 0.1f, 0.9f, 0.3f)
        )
        val layout = ReadingOrderSorter.sortPage(panels, listOf(bubble(1, 0.1f, 0.5f, 0.4f, 0.6f)), ReadingDirection.LTR)
        assertEquals(3, layout.panels.size)
        assertTrue(layout.panels.none { it.bounds.width * it.bounds.height > 0.85f })
        // el globo no se pierde: va a la viñeta más cercana
        assertEquals(1, layout.bubblesByPanel.values.sumOf { it.size })
    }
}
