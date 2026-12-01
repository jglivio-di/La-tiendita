package com.thehub.reader.vision

import androidx.compose.ui.geometry.Rect
import com.thehub.reader.model.CameraStep
import com.thehub.reader.model.DetectedBubble
import com.thehub.reader.model.DetectedPanel
import com.thehub.reader.model.OrderedBubble
import com.thehub.reader.model.OrderedPageLayout
import com.thehub.reader.model.ReadingDirection
import kotlin.math.max
import kotlin.math.min

object ReadingOrderSorter {

    fun sortPage(
        rawPanels: List<DetectedPanel>,
        rawBubbles: List<DetectedBubble>,
        direction: ReadingDirection
    ): OrderedPageLayout {
        // Los globos ya llegan separados desde LocalPageVisionAnalyzer.
        val splitBubbles = rawBubbles
        val orderedPanels = sortPanels(rawPanels, direction)

        val bubblesByPanel = mutableMapOf<Int, MutableList<DetectedBubble>>()
        orderedPanels.forEach { panel -> bubblesByPanel[panel.id] = mutableListOf() }

        for (bubble in splitBubbles) {
            val targetPanel = findBestPanelForBubble(bubble, orderedPanels) ?: continue
            bubblesByPanel[targetPanel.id]?.add(bubble)
        }

        val finalBubblesByPanel = bubblesByPanel.mapValues { (panelId, list) ->
            sortBubblesInPanel(list, direction).mapIndexed { idx, b ->
                OrderedBubble(bubble = b, panelId = panelId, orderInPanel = idx)
            }
        }

        return OrderedPageLayout(
            panels = orderedPanels,
            bubblesByPanel = finalBubblesByPanel
        )
    }

    fun buildCameraSteps(layout: OrderedPageLayout): List<CameraStep> {
        if (layout.panels.isEmpty()) return listOf(CameraStep.FullPage)

        val steps = mutableListOf<CameraStep>()
        var stepIndex = 0
        steps.add(CameraStep.FullPage)

        for (panel in layout.panels) {
            val bubbles = layout.bubblesByPanel[panel.id].orEmpty()
            stepIndex++
            steps.add(
                CameraStep.PanelFocus(
                    index = stepIndex,
                    panelId = panel.id,
                    normalizedBounds = panel.bounds,
                    normalizedPolygon = panel.polygon,
                    hasBubbles = bubbles.isNotEmpty()
                )
            )

            for (orderedBubble in bubbles) {
                val b = orderedBubble.bubble
                stepIndex++
                steps.add(
                    CameraStep.BubbleZoom(
                        index = stepIndex,
                        panelId = panel.id,
                        bubbleId = b.id,
                        normalizedBounds = b.bounds,
                        normalizedPolygon = b.polygon,
                        ocrText = b.ocrText
                    )
                )
            }
        }
        return steps
    }

    private fun sortPanels(
        panels: List<DetectedPanel>,
        direction: ReadingDirection
    ): List<DetectedPanel> {
        if (panels.size <= 1) return panels

        val byTop = panels.sortedBy { it.bounds.top }
        val rows = mutableListOf<MutableList<DetectedPanel>>()

        for (panel in byTop) {
            val matchingRow = rows.firstOrNull { row ->
                row.any { existing -> verticalOverlapRatio(existing.bounds, panel.bounds) >= 0.35f }
            }
            if (matchingRow != null) {
                matchingRow.add(panel)
            } else {
                rows.add(mutableListOf(panel))
            }
        }

        val sortedRows = rows.sortedBy { row ->
            row.map { it.bounds.center.y }.average()
        }

        return sortedRows.flatMap { row ->
            when (direction) {
                ReadingDirection.LTR -> row.sortedWith(
                    compareBy<DetectedPanel> { it.bounds.left }.thenBy { it.bounds.top }
                )
                ReadingDirection.RTL -> row.sortedWith(
                    compareByDescending<DetectedPanel> { it.bounds.right }.thenBy { it.bounds.top }
                )
            }
        }
    }

    private fun sortBubblesInPanel(
        bubbles: List<DetectedBubble>,
        direction: ReadingDirection
    ): List<DetectedBubble> {
        if (bubbles.size <= 1) return bubbles

        val byTop = bubbles.sortedBy { it.bounds.top }
        val bands = mutableListOf<MutableList<DetectedBubble>>()

        for (bubble in byTop) {
            val sameBand = bands.firstOrNull { band ->
                band.any { existing -> verticalOverlapRatio(existing.bounds, bubble.bounds) >= 0.45f }
            }
            if (sameBand != null) {
                sameBand.add(bubble)
            } else {
                bands.add(mutableListOf(bubble))
            }
        }

        val sortedBands = bands.sortedBy { band ->
            band.map { it.bounds.top }.average()
        }

        return sortedBands.flatMap { band ->
            when (direction) {
                ReadingDirection.LTR -> band.sortedBy { it.bounds.left }
                ReadingDirection.RTL -> band.sortedByDescending { it.bounds.right }
            }
        }
    }

    private fun findBestPanelForBubble(
        bubble: DetectedBubble,
        panels: List<DetectedPanel>
    ): DetectedPanel? {
        val center = bubble.bounds.center
        panels.firstOrNull { panel ->
            BubbleSplitter.isPointInPolygon(center.x, center.y, panel.polygon)
        }?.let { return it }

        return panels
            .map { panel -> panel to intersectionArea(bubble.bounds, panel.bounds) }
            .filter { (_, area) -> area > 0f }
            .maxByOrNull { (_, area) -> area }
            ?.first
    }

    private fun verticalOverlapRatio(a: Rect, b: Rect): Float {
        val overlap = max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
        val minHeight = max(1e-5f, min(a.height, b.height))
        return overlap / minHeight
    }

    private fun intersectionArea(a: Rect, b: Rect): Float {
        val w = max(0f, min(a.right, b.right) - max(a.left, b.left))
        val h = max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
        return w * h
    }
}
