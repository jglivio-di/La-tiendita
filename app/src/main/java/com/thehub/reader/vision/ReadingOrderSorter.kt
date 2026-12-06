package com.thehub.reader.vision

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.thehub.reader.model.CameraStep
import com.thehub.reader.model.DetectedBubble
import com.thehub.reader.model.DetectedPanel
import com.thehub.reader.model.OrderedBubble
import com.thehub.reader.model.OrderedPageLayout
import com.thehub.reader.model.RawPoint
import com.thehub.reader.model.ReadingDirection
import com.thehub.reader.model.ViewStyleMode
import kotlin.math.max
import kotlin.math.min

object ReadingOrderSorter {

    private const val GUTTER_TOLERANCE = 0.01f   // 1% de la página

    /** Id reservado para la "viñeta" sintética que cubre toda la página (splash pages). */
    const val FULL_PAGE_PANEL_ID = 0

    fun sortPage(
        rawPanels: List<DetectedPanel>,
        rawBubbles: List<DetectedBubble>,
        direction: ReadingDirection
    ): OrderedPageLayout {
        // Sin viñetas pero con globos (splash page): la página completa hace de viñeta,
        // así los globos siguen teniendo su paso de zoom.
        val panels = if (rawPanels.isEmpty() && rawBubbles.isNotEmpty()) {
            listOf(fullPagePanel())
        } else {
            rawPanels
        }
        val orderedPanels = sortPanels(panels, direction)

        val bubblesByPanel = mutableMapOf<Int, MutableList<DetectedBubble>>()
        orderedPanels.forEach { panel -> bubblesByPanel[panel.id] = mutableListOf() }

        for (bubble in rawBubbles) {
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

    private fun fullPagePanel() = DetectedPanel(
        id = FULL_PAGE_PANEL_ID,
        bounds = Rect(0f, 0f, 1f, 1f),
        polygon = listOf(RawPoint(0f, 0f), RawPoint(1f, 0f), RawPoint(1f, 1f), RawPoint(0f, 1f))
    )

    fun buildCameraSteps(
        layout: OrderedPageLayout,
        viewMode: ViewStyleMode = ViewStyleMode.GUIDED,
        isCoverPage: Boolean = false
    ): List<CameraStep> {
        if (viewMode == ViewStyleMode.FULL_PAGE || layout.panels.isEmpty()) {
            return listOf(CameraStep.FullPage)
        }
        val totalBubbles = layout.bubblesByPanel.values.sumOf { it.size }
        if (isCoverPage && totalBubbles == 0 && layout.panels.size <= 1) {
            return listOf(CameraStep.FullPage)
        }

        val steps = mutableListOf<CameraStep>()
        var stepIndex = 0
        steps.add(CameraStep.FullPage)

        for (panel in layout.panels) {
            val bubbles = layout.bubblesByPanel[panel.id].orEmpty()
            if (panel.id != FULL_PAGE_PANEL_ID) {
                // Expandir suavemente el recorte de la viñeta para no mutilar globos que
                // sobrepasan el borde del marco de la viñeta.
                var effLeft = panel.bounds.left
                var effTop = panel.bounds.top
                var effRight = panel.bounds.right
                var effBottom = panel.bounds.bottom
                for (ob in bubbles) {
                    val bb = ob.bubble.bounds
                    if (bb.left < effLeft) effLeft = bb.left
                    if (bb.top < effTop) effTop = bb.top
                    if (bb.right > effRight) effRight = bb.right
                    if (bb.bottom > effBottom) effBottom = bb.bottom
                }
                val expandedBounds = if (bubbles.isNotEmpty() &&
                    (effLeft < panel.bounds.left || effTop < panel.bounds.top ||
                        effRight > panel.bounds.right || effBottom > panel.bounds.bottom)
                ) {
                    val pad = 0.006f
                    Rect(
                        left = (effLeft - pad).coerceIn(0f, 1f),
                        top = (effTop - pad).coerceIn(0f, 1f),
                        right = (effRight + pad).coerceIn(0f, 1f),
                        bottom = (effBottom + pad).coerceIn(0f, 1f)
                    )
                } else {
                    panel.bounds
                }

                stepIndex++
                steps.add(
                    CameraStep.PanelFocus(
                        index = stepIndex,
                        panelId = panel.id,
                        normalizedBounds = expandedBounds,
                        normalizedPolygon = panel.polygon,
                        hasBubbles = bubbles.isNotEmpty()
                    )
                )
            }

            if (viewMode == ViewStyleMode.GUIDED) {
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
        }
        return steps
    }

    /**
     * Orden de viñetas por corte XY recursivo: se corta en calles horizontales (filas, de arriba
     * abajo); si no hay, en verticales (columnas, según LTR/RTL); y se repite dentro de cada bloque.
     * Resuelve el caso de una viñeta alta junto a otras apiladas, que el agrupado por filas rompía.
     * Si no hay un corte limpio (viñetas solapadas o diagonales) cae al agrupado por filas.
     */
    private fun sortPanels(
        panels: List<DetectedPanel>,
        direction: ReadingDirection
    ): List<DetectedPanel> = xyCut(panels, direction, depth = 0)

    private fun xyCut(
        items: List<DetectedPanel>,
        direction: ReadingDirection,
        depth: Int
    ): List<DetectedPanel> {
        if (items.size <= 1) return items
        if (depth > 8) return sortPanelsByRows(items, direction)

        val rows = splitByGaps(items, horizontalAxis = false)
        if (rows.size > 1) return rows.flatMap { xyCut(it, direction, depth + 1) }

        val columns = splitByGaps(items, horizontalAxis = true)
        if (columns.size > 1) {
            val ordered = if (direction == ReadingDirection.RTL) columns.reversed() else columns
            return ordered.flatMap { xyCut(it, direction, depth + 1) }
        }
        return sortPanelsByRows(items, direction)
    }

    /**
     * Agrupa por huecos libres a lo largo de un eje. horizontalAxis=true mide en X (devuelve
     * columnas de izquierda a derecha); false mide en Y (devuelve filas de arriba hacia abajo).
     * Tolera un solapamiento mínimo por ruido del detector.
     */
    private fun splitByGaps(
        items: List<DetectedPanel>,
        horizontalAxis: Boolean
    ): List<List<DetectedPanel>> {
        fun start(p: DetectedPanel) = if (horizontalAxis) p.bounds.left else p.bounds.top
        fun end(p: DetectedPanel) = if (horizontalAxis) p.bounds.right else p.bounds.bottom

        val sorted = items.sortedBy { start(it) }
        val groups = mutableListOf<MutableList<DetectedPanel>>()
        var groupEnd = Float.NEGATIVE_INFINITY
        for (item in sorted) {
            if (groups.isEmpty() || start(item) >= groupEnd - GUTTER_TOLERANCE) {
                groups.add(mutableListOf(item))
                groupEnd = end(item)
            } else {
                groups.last().add(item)
                groupEnd = max(groupEnd, end(item))
            }
        }
        return groups
    }

    private fun sortPanelsByRows(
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
        if (panels.isEmpty()) return null
        val center = bubble.bounds.center

        // 1) Viñetas que contienen el centro del globo; si hay varias, la más chica (la más específica)
        panels.filter { containsPoint(it, center) }
            .minByOrNull { it.bounds.width * it.bounds.height }
            ?.let { return it }

        // 2) Mayor intersección
        panels
            .map { panel -> panel to intersectionArea(bubble.bounds, panel.bounds) }
            .filter { (_, area) -> area > 0f }
            .maxByOrNull { (_, area) -> area }
            ?.let { return it.first }

        // 3) Respaldo: la viñeta más cercana. Antes el globo se descartaba en silencio.
        return panels.minByOrNull { distanceToRect(center, it.bounds) }
    }

    /** Polígono real si la viñeta no es un rectángulo (más de 4 puntos); si no, su recuadro. */
    private fun containsPoint(panel: DetectedPanel, p: Offset): Boolean =
        if (panel.polygon.size > 4) {
            BubbleSplitter.isPointInPolygon(p.x, p.y, panel.polygon)
        } else {
            panel.bounds.contains(p)
        }

    private fun distanceToRect(point: Offset, rect: Rect): Float {
        val dx = max(max(rect.left - point.x, 0f), point.x - rect.right)
        val dy = max(max(rect.top - point.y, 0f), point.y - rect.bottom)
        return dx * dx + dy * dy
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
