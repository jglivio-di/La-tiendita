package com.thehub.reader.vision

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.thehub.reader.model.CameraStep
import com.thehub.reader.model.DetectedBubble
import com.thehub.reader.model.DetectedPanel
import com.thehub.reader.model.HalfLayout
import com.thehub.reader.model.OrderedBubble
import com.thehub.reader.model.OrderedPageLayout
import com.thehub.reader.model.RawPoint
import com.thehub.reader.model.ReadingDirection
import kotlin.math.max
import kotlin.math.min

object ReadingOrderSorter {

    private const val GUTTER_TOLERANCE = 0.01f   // 1% de la página

    /** Ids reservados (<= 0) para viñetas sintéticas que cubren toda la página o una mitad. */
    const val FULL_PAGE_PANEL_ID = 0

    /**
     * Ordena viñetas y globos. Con [splitSpread] (página doble apaisada) se reparte todo por mitades
     * (centro en X < 0,5 = mitad izquierda) y cada mitad se ordena por separado; el orden de las
     * mitades sigue la dirección de lectura (RTL: primero la derecha).
     */
    fun sortPage(
        rawPanels: List<DetectedPanel>,
        rawBubbles: List<DetectedBubble>,
        direction: ReadingDirection,
        splitSpread: Boolean = false
    ): OrderedPageLayout {
        if (!splitSpread) {
            return sortSingle(rawPanels, rawBubbles, direction, FULL_PAGE_PANEL_ID, Rect(0f, 0f, 1f, 1f))
        }
        val leftBounds = Rect(0f, 0f, 0.5f, 1f)
        val rightBounds = Rect(0.5f, 0f, 1f, 1f)
        val left = sortSingle(
            rawPanels.filter { it.bounds.center.x < 0.5f },
            rawBubbles.filter { it.bounds.center.x < 0.5f },
            direction, FULL_PAGE_PANEL_ID, leftBounds
        )
        val right = sortSingle(
            rawPanels.filter { it.bounds.center.x >= 0.5f },
            rawBubbles.filter { it.bounds.center.x >= 0.5f },
            direction, FULL_PAGE_PANEL_ID - 1, rightBounds
        )
        val ordered = if (direction == ReadingDirection.RTL) {
            listOf(right to rightBounds, left to leftBounds)
        } else {
            listOf(left to leftBounds, right to rightBounds)
        }
        return OrderedPageLayout(
            panels = ordered.flatMap { it.first.panels },
            bubblesByPanel = ordered.fold(emptyMap()) { acc, (layout, _) -> acc + layout.bubblesByPanel },
            halves = ordered.map { (layout, bounds) -> HalfLayout(bounds, layout.panels.map { it.id }) }
        )
    }

    private fun sortSingle(
        rawPanels: List<DetectedPanel>,
        rawBubbles: List<DetectedBubble>,
        direction: ReadingDirection,
        syntheticId: Int,
        syntheticBounds: Rect
    ): OrderedPageLayout {
        // Sin viñetas pero con globos (splash page): el área completa hace de viñeta
        val panels = if (rawPanels.isEmpty() && rawBubbles.isNotEmpty()) {
            listOf(syntheticPanel(syntheticId, syntheticBounds))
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
        return OrderedPageLayout(panels = orderedPanels, bubblesByPanel = finalBubblesByPanel)
    }

    private fun syntheticPanel(id: Int, bounds: Rect) = DetectedPanel(
        id = id,
        bounds = bounds,
        polygon = listOf(
            RawPoint(bounds.left, bounds.top), RawPoint(bounds.right, bounds.top),
            RawPoint(bounds.right, bounds.bottom), RawPoint(bounds.left, bounds.bottom)
        )
    )

    fun buildCameraSteps(layout: OrderedPageLayout): List<CameraStep> {
        if (layout.panels.isEmpty() && layout.halves.isEmpty()) return listOf(CameraStep.FullPage)

        val steps = mutableListOf<CameraStep>()

        fun addPanel(panel: DetectedPanel) {
            val bubbles = layout.bubblesByPanel[panel.id].orEmpty()
            // Las viñetas sintéticas (id <= 0) no tienen paso propio: sería igual a la vista completa
            if (panel.id > 0) {
                steps.add(
                    CameraStep.PanelFocus(
                        index = steps.size,
                        panelId = panel.id,
                        normalizedBounds = panel.bounds,
                        normalizedPolygon = panel.polygon,
                        hasBubbles = bubbles.isNotEmpty()
                    )
                )
            }
            for (orderedBubble in bubbles) {
                val b = orderedBubble.bubble
                steps.add(
                    CameraStep.BubbleZoom(
                        index = steps.size,
                        panelId = panel.id,
                        bubbleId = b.id,
                        normalizedBounds = b.bounds,
                        normalizedPolygon = b.polygon,
                        ocrText = b.ocrText
                    )
                )
            }
        }

        if (layout.halves.isNotEmpty()) {
            val panelsById = layout.panels.associateBy { it.id }
            for (half in layout.halves) {
                steps.add(CameraStep.HalfPage(index = steps.size, normalizedBounds = half.bounds))
                half.panelIds.mapNotNull { panelsById[it] }.forEach { addPanel(it) }
            }
        } else {
            steps.add(CameraStep.FullPage)
            layout.panels.forEach { addPanel(it) }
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
