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
        direction: ReadingDirection,
        pageAspectRatio: Float = 0.67f
    ): OrderedPageLayout {
        val isDoubleSpread = pageAspectRatio >= 1.15f
        val basePanels = if (rawPanels.isEmpty() && rawBubbles.isNotEmpty()) {
            listOf(fullPagePanel())
        } else {
            rawPanels
        }

        val spreadPanels = if (isDoubleSpread) {
            splitDoubleSpreadPanels(basePanels, rawBubbles, pageAspectRatio)
        } else {
            basePanels
        }
        val orderedPanels = sortPanels(spreadPanels, direction, isDoubleSpread, rawBubbles)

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

    /**
     * Si la página es una doble página (aspecto apaisado >= 1.15) o tiene un panel panorámico
     * que cruza ambos lados, calcula una línea de corte X cerca del centro evitando atravesar
     * cualquier globo de diálogo (bubble-aware cut).
     */
    private fun splitDoubleSpreadPanels(
        panels: List<DetectedPanel>,
        bubbles: List<DetectedBubble>,
        pageAspectRatio: Float
    ): List<DetectedPanel> {
        val out = mutableListOf<DetectedPanel>()
        var nextSynthId = (panels.maxOfOrNull { it.id } ?: 0) + 100

        // Caso sin viñetas en página doble: crea dos medias páginas limpias sin cortar globos.
        if (panels.isEmpty()) {
            val cutX = findBubbleAwareCutX(0f, 1f, bubbles)
            out.add(rectPanel(nextSynthId++, Rect(0f, 0f, cutX, 1f)))
            out.add(rectPanel(nextSynthId++, Rect(cutX, 0f, 1f, 1f)))
            return out
        }

        for (panel in panels) {
            val r = panel.bounds
            val crossesCenter = r.left < 0.42f && r.right > 0.58f
            val isWideSpreadPanel = r.width > 0.72f && (r.width * pageAspectRatio) > (r.height * 1.25f)
            if (crossesCenter && isWideSpreadPanel) {
                val cutX = findBubbleAwareCutX(r.left, r.right, bubbles)
                if (cutX - r.left >= 0.20f && r.right - cutX >= 0.20f) {
                    out.add(rectPanel(nextSynthId++, Rect(r.left, r.top, cutX, r.bottom)))
                    out.add(rectPanel(nextSynthId++, Rect(cutX, r.top, r.right, r.bottom)))
                    continue
                }
            }
            out.add(panel)
        }
        return out
    }

    private fun findBubbleAwareCutX(
        minX: Float,
        maxX: Float,
        bubbles: List<DetectedBubble>
    ): Float {
        val mid = (minX + maxX) * 0.5f
        val lo = (minX + (maxX - minX) * 0.38f)
        val hi = (minX + (maxX - minX) * 0.62f)
        var bestX = mid
        var bestPenalty = Float.MAX_VALUE
        val samples = 25
        for (i in 0..samples) {
            val x = lo + (hi - lo) * (i.toFloat() / samples)
            var overlapPenalty = 0f
            for (b in bubbles) {
                if (x > b.bounds.left - 0.008f && x < b.bounds.right + 0.008f) {
                    // Penaliza cortar un globo; menor penalización cerca de su borde si es inevitable
                    val distFromEdge = min(x - b.bounds.left, b.bounds.right - x).coerceAtLeast(0f)
                    overlapPenalty += 1f + distFromEdge * 10f
                }
            }
            val centerBias = kotlin.math.abs(x - mid) * 0.25f
            val score = overlapPenalty + centerBias
            if (score < bestPenalty) {
                bestPenalty = score
                bestX = x
            }
        }
        return bestX
    }

    private fun rectPanel(id: Int, r: Rect) = DetectedPanel(
        id = id,
        bounds = r,
        polygon = listOf(RawPoint(r.left, r.top), RawPoint(r.right, r.top), RawPoint(r.right, r.bottom), RawPoint(r.left, r.bottom))
    )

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

        val allBubbles = layout.bubblesByPanel.values.flatten().map { it.bubble }
        for (panel in layout.panels) {
            val bubbles = layout.bubblesByPanel[panel.id].orEmpty()
            if (panel.id != FULL_PAGE_PANEL_ID) {
                // Expandir el recorte de la viñeta para incluir todos sus globos + cualquier globo
                // fronterizo que solape >= 20% con la viñeta, más margen protector para no mutilar diálogos.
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
                for (b in allBubbles) {
                    val bArea = (b.bounds.width * b.bounds.height).coerceAtLeast(1e-6f)
                    if (intersectionArea(panel.bounds, b.bounds) / bArea >= 0.20f) {
                        if (b.bounds.left < effLeft) effLeft = b.bounds.left
                        if (b.bounds.top < effTop) effTop = b.bounds.top
                        if (b.bounds.right > effRight) effRight = b.bounds.right
                        if (b.bounds.bottom > effBottom) effBottom = b.bounds.bottom
                    }
                }

                val pad = 0.012f
                val expandedBounds = Rect(
                    left = (effLeft - pad).coerceIn(0f, 1f),
                    top = (effTop - pad).coerceIn(0f, 1f),
                    right = (effRight + pad).coerceIn(0f, 1f),
                    bottom = (effBottom + pad).coerceIn(0f, 1f)
                )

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
        direction: ReadingDirection,
        isDoubleSpread: Boolean = false,
        bubbles: List<DetectedBubble> = emptyList()
    ): List<DetectedPanel> {
        if (isDoubleSpread && panels.size > 1) {
            val cutX = findBubbleAwareCutX(0f, 1f, bubbles)
            val leftHalf = panels.filter { it.bounds.center.x <= cutX }
            val rightHalf = panels.filter { it.bounds.center.x > cutX }
            if (leftHalf.isNotEmpty() && rightHalf.isNotEmpty()) {
                val first = if (direction == ReadingDirection.RTL) rightHalf else leftHalf
                val second = if (direction == ReadingDirection.RTL) leftHalf else rightHalf
                return xyCut(first, direction, depth = 0) + xyCut(second, direction, depth = 0)
            }
        }
        return xyCut(panels, direction, depth = 0)
    }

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
