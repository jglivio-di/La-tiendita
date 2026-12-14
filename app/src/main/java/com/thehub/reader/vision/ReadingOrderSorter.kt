package com.thehub.reader.vision

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.thehub.reader.model.BubbleLeafComponent
import com.thehub.reader.model.CameraStep
import com.thehub.reader.model.DetectedBubble
import com.thehub.reader.model.DetectedPanel
import com.thehub.reader.model.OrderedBubble
import com.thehub.reader.model.OrderedPageLayout
import com.thehub.reader.model.PageComponent
import com.thehub.reader.model.PageRootComponent
import com.thehub.reader.model.PanelCompositeComponent
import com.thehub.reader.model.RawPoint
import com.thehub.reader.model.ReadingDirection
import com.thehub.reader.model.SpreadHalfComponent
import com.thehub.reader.model.ViewStyleMode
import kotlin.math.max
import kotlin.math.min

/**
 * Patrón Strategy (GoF Cap. 2.3 / Cap. 5):
 * Encapsula la regla de ordenamiento espacial de viñetas y globos según la tradición editorial
 * (`LtrComicReadingStrategy` occidental vs `RtlMangaReadingStrategy` manga), evitando
 * condicionales duplicados dentro del corte XY recursivo.
 */
interface ReadingOrderStrategy {
    val direction: ReadingDirection
    fun orderColumns(columns: List<List<DetectedPanel>>): List<List<DetectedPanel>>
    fun sortPanelRow(row: List<DetectedPanel>): List<DetectedPanel>
    fun sortBubbleBand(band: List<DetectedBubble>): List<DetectedBubble>
}

object LtrComicReadingStrategy : ReadingOrderStrategy {
    override val direction: ReadingDirection = ReadingDirection.LTR

    override fun orderColumns(columns: List<List<DetectedPanel>>): List<List<DetectedPanel>> = columns

    override fun sortPanelRow(row: List<DetectedPanel>): List<DetectedPanel> =
        row.sortedWith(compareBy<DetectedPanel> { it.bounds.left }.thenBy { it.bounds.top })

    override fun sortBubbleBand(band: List<DetectedBubble>): List<DetectedBubble> =
        band.sortedWith(compareBy<DetectedBubble> { it.bounds.left }.thenBy { it.bounds.top })
}

object RtlMangaReadingStrategy : ReadingOrderStrategy {
    override val direction: ReadingDirection = ReadingDirection.RTL

    override fun orderColumns(columns: List<List<DetectedPanel>>): List<List<DetectedPanel>> =
        columns.asReversed()

    override fun sortPanelRow(row: List<DetectedPanel>): List<DetectedPanel> =
        row.sortedWith(compareByDescending<DetectedPanel> { it.bounds.right }.thenBy { it.bounds.top })

    override fun sortBubbleBand(band: List<DetectedBubble>): List<DetectedBubble> =
        band.sortedWith(compareByDescending<DetectedBubble> { it.bounds.right }.thenBy { it.bounds.top })
}

object ReadingOrderSorter {

    private const val GUTTER_TOLERANCE = 0.022f   // 2.2% tolerancia ante solapamiento menor de cajas YOLO

    /** Id reservado para la "viñeta" sintética que cubre toda la página (splash pages). */
    const val FULL_PAGE_PANEL_ID = 0

    fun strategyFor(direction: ReadingDirection): ReadingOrderStrategy =
        if (direction == ReadingDirection.RTL) RtlMangaReadingStrategy else LtrComicReadingStrategy

    fun sortPage(
        rawPanels: List<DetectedPanel>,
        rawBubbles: List<DetectedBubble>,
        direction: ReadingDirection,
        pageAspectRatio: Float = 0.67f,
        visualProfile: ComicVisualProfile = ComicVisualProfile.DEFAULT
    ): OrderedPageLayout {
        val strategy = strategyFor(direction)
        val isDoubleSpread = when (visualProfile.pageFormat) {
            ComicPageFormat.WEBTOON_STRIP -> false
            ComicPageFormat.DOUBLE_SPREAD -> pageAspectRatio >= 1.18f
            ComicPageFormat.STANDARD_PAGE -> pageAspectRatio >= 1.28f
        }
        // Composición conflictiva (caja de página completa con sub-viñetas adentro): se descarta solo
        // el contenedor; las sub-viñetas reales se conservan (antes se perdían todas)
        val sanePanels = dropConflictingContainers(rawPanels)
        val basePanels = if (sanePanels.isEmpty() && rawBubbles.isNotEmpty()) {
            listOf(fullPagePanel())
        } else {
            sanePanels
        }

        val spreadPanels = if (isDoubleSpread) {
            splitDoubleSpreadPanels(basePanels, rawBubbles, pageAspectRatio)
        } else {
            basePanels
        }
        val orderedPanels = sortPanels(spreadPanels, strategy, isDoubleSpread, rawBubbles)

        val bubblesByPanel = mutableMapOf<Int, MutableList<DetectedBubble>>()
        orderedPanels.forEach { panel -> bubblesByPanel[panel.id] = mutableListOf() }

        for (bubble in rawBubbles) {
            val targetPanel = findBestPanelForBubble(bubble, orderedPanels) ?: continue
            bubblesByPanel[targetPanel.id]?.add(bubble)
        }

        val finalBubblesByPanel = bubblesByPanel.mapValues { (panelId, list) ->
            sortBubblesInPanel(list, strategy).mapIndexed { idx, b ->
                OrderedBubble(bubble = b, panelId = panelId, orderInPanel = idx)
            }
        }

        val rootComposite = buildCompositeTree(
            orderedPanels = orderedPanels,
            bubblesByPanel = finalBubblesByPanel,
            rawBubbles = rawBubbles,
            direction = direction,
            isDoubleSpread = isDoubleSpread
        )

        return OrderedPageLayout(
            panels = orderedPanels,
            bubblesByPanel = finalBubblesByPanel,
            rootComponent = rootComposite
        )
    }

    private fun buildCompositeTree(
        orderedPanels: List<DetectedPanel>,
        bubblesByPanel: Map<Int, List<OrderedBubble>>,
        rawBubbles: List<DetectedBubble>,
        direction: ReadingDirection,
        isDoubleSpread: Boolean
    ): PageRootComponent {
        val panelNodes = orderedPanels.map { panel ->
            val leaves = bubblesByPanel[panel.id].orEmpty().map { BubbleLeafComponent(it) }
            PanelCompositeComponent(
                panel = panel,
                isSyntheticFullPage = (panel.id == FULL_PAGE_PANEL_ID),
                bubbleLeaves = leaves
            )
        }

        val children: List<PageComponent> = if (isDoubleSpread && panelNodes.size > 1) {
            val cutX = findBubbleAwareCutX(0f, 1f, rawBubbles)
            val leftNodes = panelNodes.filter { it.bounds.center.x <= cutX }
            val rightNodes = panelNodes.filter { it.bounds.center.x > cutX }
            if (leftNodes.isNotEmpty() && rightNodes.isNotEmpty()) {
                val leftHalf = SpreadHalfComponent(Rect(0f, 0f, cutX, 1f), leftNodes)
                val rightHalf = SpreadHalfComponent(Rect(cutX, 0f, 1f, 1f), rightNodes)
                if (direction == ReadingDirection.RTL) listOf(rightHalf, leftHalf) else listOf(leftHalf, rightHalf)
            } else {
                panelNodes
            }
        } else {
            panelNodes
        }

        return PageRootComponent(
            direction = direction,
            isDoubleSpread = isDoubleSpread,
            children = children
        )
    }

    private fun splitDoubleSpreadPanels(
        panels: List<DetectedPanel>,
        bubbles: List<DetectedBubble>,
        pageAspectRatio: Float
    ): List<DetectedPanel> {
        val out = mutableListOf<DetectedPanel>()
        var nextSynthId = (panels.maxOfOrNull { it.id } ?: 0) + 100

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
            val hasCenterStraddlingBubble = bubbles.any { b ->
                b.bounds.left < 0.47f && b.bounds.right > 0.53f &&
                    b.bounds.center.y in r.top..r.bottom
            }
            if (crossesCenter && isWideSpreadPanel && !hasCenterStraddlingBubble) {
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
        if (viewMode == ViewStyleMode.FULL_PAGE || viewMode == ViewStyleMode.WEBTOON || layout.panels.isEmpty()) {
            return listOf(CameraStep.FullPage)
        }
        val totalBubbles = layout.bubblesByPanel.values.sumOf { it.size }
        if (isCoverPage && totalBubbles == 0 && layout.panels.size <= 1) {
            return listOf(CameraStep.FullPage)
        }

        val steps = mutableListOf<CameraStep>()
        var stepIndex = 0
        steps.add(CameraStep.FullPage)

        val root = layout.rootComponent
        val panelNodes: List<PanelCompositeComponent> = root?.panelComponents() ?: layout.panels.map { panel ->
            PanelCompositeComponent(
                panel = panel,
                isSyntheticFullPage = (panel.id == FULL_PAGE_PANEL_ID),
                bubbleLeaves = layout.bubblesByPanel[panel.id].orEmpty().map { BubbleLeafComponent(it) }
            )
        }
        val allBubbles = panelNodes.flatMap { it.collectBubbles() }.map { it.bubble }

        for (panelNode in panelNodes) {
            if (!panelNode.isSyntheticFullPage) {
                val expandedBounds = panelNode.computeExpandedCameraBounds(allBubbles)
                stepIndex++
                steps.add(
                    CameraStep.PanelFocus(
                        index = stepIndex,
                        panelId = panelNode.panel.id,
                        normalizedBounds = expandedBounds,
                        normalizedPolygon = panelNode.polygon,
                        hasBubbles = panelNode.bubbleLeaves.isNotEmpty()
                    )
                )
            }

            if (viewMode == ViewStyleMode.GUIDED) {
                for (leaf in panelNode.bubbleLeaves) {
                    val b = leaf.orderedBubble.bubble
                    stepIndex++
                    steps.add(
                        CameraStep.BubbleZoom(
                            index = stepIndex,
                            panelId = panelNode.panel.id,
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

    private fun sortPanels(
        panels: List<DetectedPanel>,
        strategy: ReadingOrderStrategy,
        isDoubleSpread: Boolean = false,
        bubbles: List<DetectedBubble> = emptyList()
    ): List<DetectedPanel> {
        if (isDoubleSpread && panels.size > 1) {
            val cutX = findBubbleAwareCutX(0f, 1f, bubbles)
            val leftHalf = panels.filter { it.bounds.center.x <= cutX }
            val rightHalf = panels.filter { it.bounds.center.x > cutX }
            if (leftHalf.isNotEmpty() && rightHalf.isNotEmpty()) {
                val first = if (strategy.direction == ReadingDirection.RTL) rightHalf else leftHalf
                val second = if (strategy.direction == ReadingDirection.RTL) leftHalf else rightHalf
                return xyCut(first, strategy, depth = 0) + xyCut(second, strategy, depth = 0)
            }
        }
        return xyCut(panels, strategy, depth = 0)
    }

    private fun xyCut(
        items: List<DetectedPanel>,
        strategy: ReadingOrderStrategy,
        depth: Int
    ): List<DetectedPanel> {
        if (items.size <= 1) return items
        if (depth > 8) return sortPanelsByRows(items, strategy)

        val rows = splitByGaps(items, horizontalAxis = false)
        if (rows.size > 1) return rows.flatMap { xyCut(it, strategy, depth + 1) }

        val columns = splitByGaps(items, horizontalAxis = true)
        // Solo usar orden por columnas cuando hay al menos una viñeta alta (p. ej. columna única)
        // frente a varias apiladas; una grilla pareja siempre debe leerse por filas (LTR / RTL).
        val hasColumnSpanningPanel = columns.size > 1 &&
            columns.any { it.size == 1 } &&
            columns.any { it.size >= 2 }
        if (hasColumnSpanningPanel) {
            return strategy.orderColumns(columns).flatMap { xyCut(it, strategy, depth + 1) }
        }
        return sortPanelsByRows(items, strategy)
    }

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
        strategy: ReadingOrderStrategy
    ): List<DetectedPanel> {
        if (panels.size <= 1) return panels

        val byTop = panels.sortedBy { it.bounds.top }
        val rows = mutableListOf<MutableList<DetectedPanel>>()

        for (panel in byTop) {
            val matchingRow = rows.firstOrNull { row ->
                val anchor = row.first()
                verticalOverlapRatio(anchor.bounds, panel.bounds) >= 0.45f &&
                    kotlin.math.abs(anchor.bounds.center.y - panel.bounds.center.y) <=
                    min(anchor.bounds.height, panel.bounds.height) * 0.65f
            }
            if (matchingRow != null) {
                matchingRow.add(panel)
            } else {
                rows.add(mutableListOf(panel))
            }
        }

        val sortedRows = rows.sortedBy { row ->
            row.minOf { it.bounds.top }
        }

        return sortedRows.flatMap { row -> strategy.sortPanelRow(row) }
    }

    private fun sortBubblesInPanel(
        bubbles: List<DetectedBubble>,
        strategy: ReadingOrderStrategy
    ): List<DetectedBubble> {
        if (bubbles.size <= 1) return bubbles

        val byTop = bubbles.sortedBy { it.bounds.top }
        val bands = mutableListOf<MutableList<DetectedBubble>>()

        for (bubble in byTop) {
            val sameBand = bands.firstOrNull { band ->
                val anchor = band.first()
                verticalOverlapRatio(anchor.bounds, bubble.bounds) >= 0.42f
            }
            if (sameBand != null) {
                sameBand.add(bubble)
            } else {
                bands.add(mutableListOf(bubble))
            }
        }

        val sortedBands = bands.sortedBy { band ->
            band.minOf { it.bounds.top }
        }

        return sortedBands.flatMap { band -> strategy.sortBubbleBand(band) }
    }

    /**
     * Padre-hijo por Intersection over Area (IoA) del GLOBO: la viñeta que contiene la mayor parte del
     * globo es su padre (>= 60% = pertenencia clara). Si cruza dos viñetas gana la de mayor IoA y, en
     * empate, la más chica; la cámara luego encuadra viñeta + globo, así que no se corta por la mitad.
     */
    private fun findBestPanelForBubble(
        bubble: DetectedBubble,
        panels: List<DetectedPanel>
    ): DetectedPanel? {
        if (panels.isEmpty()) return null
        val bubbleArea = (bubble.bounds.width * bubble.bounds.height).coerceAtLeast(1e-6f)
        val scored = panels.map { it to intersectionArea(bubble.bounds, it.bounds) / bubbleArea }
        val best = scored.maxOf { it.second }
        if (best > 0f) {
            return scored
                .filter { it.second >= best - 0.02f }
                .minByOrNull { it.first.bounds.width * it.first.bounds.height }
                ?.first
        }
        // Respaldo: la viñeta más cercana (antes el globo se descartaba en silencio)
        return panels.minByOrNull { distanceToRect(bubble.bounds.center, it.bounds) }
    }

    /** Quita las cajas que cubren >85% de la página y contienen >= 3 sub-viñetas (contenedor erróneo). */
    private fun dropConflictingContainers(panels: List<DetectedPanel>): List<DetectedPanel> {
        if (panels.size < 4) return panels
        val containers = panels.filter { big ->
            big.bounds.width * big.bounds.height > 0.85f &&
                panels.count {
                    it !== big && big.bounds.contains(it.bounds.center) &&
                        it.bounds.width * it.bounds.height < 0.5f
                } >= 3
        }
        return if (containers.isEmpty()) panels else panels.filterNot { p -> containers.any { it === p } }
    }

    private fun isConflictingLayout(panels: List<DetectedPanel>): Boolean {
        if (panels.size < 4) return false
        return panels
            .filter { it.bounds.width * it.bounds.height > 0.85f }
            .any { big ->
                panels.count {
                    it !== big && big.bounds.contains(it.bounds.center) &&
                        it.bounds.width * it.bounds.height < 0.5f
                } >= 3
            }
    }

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
