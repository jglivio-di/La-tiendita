package com.thehub.reader.model

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.thehub.reader.vision.BubbleSplitter
import kotlin.math.max
import kotlin.math.min

/**
 * Patrón Composite (GoF Cap. 2.2 / Cap. 4):
 * Representa la jerarquía espacial de una página de cómic (`Página -> Mitad -> Viñeta -> Globo`)
 * bajo una interfaz uniforme [PageComponent], eliminando casos especiales entre páginas simples,
 * dobles páginas apaisadas (spreads) y splash pages sin viñetas.
 */
sealed interface PageComponent {
    val bounds: Rect
    val polygon: List<RawPoint>
    val children: List<PageComponent>

    fun contains(point: Offset): Boolean =
        if (polygon.size > 4) {
            BubbleSplitter.isPointInPolygon(point.x, point.y, polygon)
        } else {
            bounds.contains(point)
        }

    fun collectBubbles(): List<OrderedBubble> =
        children.flatMap { it.collectBubbles() }

    fun collectPanels(): List<DetectedPanel> =
        children.flatMap { it.collectPanels() }
}

data class BubbleLeafComponent(
    val orderedBubble: OrderedBubble
) : PageComponent {
    override val bounds: Rect get() = orderedBubble.bubble.bounds
    override val polygon: List<RawPoint> get() = orderedBubble.bubble.polygon
    override val children: List<PageComponent> get() = emptyList()

    override fun collectBubbles(): List<OrderedBubble> = listOf(orderedBubble)
}

data class PanelCompositeComponent(
    val panel: DetectedPanel,
    val isSyntheticFullPage: Boolean,
    val bubbleLeaves: List<BubbleLeafComponent>
) : PageComponent {
    override val bounds: Rect get() = panel.bounds
    override val polygon: List<RawPoint> get() = panel.polygon
    override val children: List<PageComponent> get() = bubbleLeaves

    override fun collectPanels(): List<DetectedPanel> = listOf(panel)

    /** Calcula el encuadre protegido de la viñeta absorbiendo sus globos y globos fronterizos. */
    fun computeExpandedCameraBounds(allPageBubbles: List<DetectedBubble>, pad: Float = 0.012f): Rect {
        var effLeft = panel.bounds.left
        var effTop = panel.bounds.top
        var effRight = panel.bounds.right
        var effBottom = panel.bounds.bottom

        for (leaf in bubbleLeaves) {
            val bb = leaf.bounds
            if (bb.left < effLeft) effLeft = bb.left
            if (bb.top < effTop) effTop = bb.top
            if (bb.right > effRight) effRight = bb.right
            if (bb.bottom > effBottom) effBottom = bb.bottom
        }
        for (b in allPageBubbles) {
            val bArea = (b.bounds.width * b.bounds.height).coerceAtLeast(1e-6f)
            val w = max(0f, min(panel.bounds.right, b.bounds.right) - max(panel.bounds.left, b.bounds.left))
            val h = max(0f, min(panel.bounds.bottom, b.bounds.bottom) - max(panel.bounds.top, b.bounds.top))
            if ((w * h) / bArea >= 0.20f) {
                if (b.bounds.left < effLeft) effLeft = b.bounds.left
                if (b.bounds.top < effTop) effTop = b.bounds.top
                if (b.bounds.right > effRight) effRight = b.bounds.right
                if (b.bounds.bottom > effBottom) effBottom = b.bounds.bottom
            }
        }
        return Rect(
            left = (effLeft - pad).coerceIn(0f, 1f),
            top = (effTop - pad).coerceIn(0f, 1f),
            right = (effRight + pad).coerceIn(0f, 1f),
            bottom = (effBottom + pad).coerceIn(0f, 1f)
        )
    }
}

data class SpreadHalfComponent(
    override val bounds: Rect,
    val panelNodes: List<PanelCompositeComponent>
) : PageComponent {
    override val polygon: List<RawPoint> = listOf(
        RawPoint(bounds.left, bounds.top),
        RawPoint(bounds.right, bounds.top),
        RawPoint(bounds.right, bounds.bottom),
        RawPoint(bounds.left, bounds.bottom)
    )
    override val children: List<PageComponent> get() = panelNodes
}

data class PageRootComponent(
    val direction: ReadingDirection,
    val isDoubleSpread: Boolean,
    override val children: List<PageComponent>
) : PageComponent {
    override val bounds: Rect = Rect(0f, 0f, 1f, 1f)
    override val polygon: List<RawPoint> = listOf(
        RawPoint(0f, 0f), RawPoint(1f, 0f), RawPoint(1f, 1f), RawPoint(0f, 1f)
    )

    fun panelComponents(): List<PanelCompositeComponent> =
        children.flatMap { child ->
            when (child) {
                is PanelCompositeComponent -> listOf(child)
                is SpreadHalfComponent -> child.panelNodes
                else -> emptyList()
            }
        }
}
