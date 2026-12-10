package com.thehub.reader.vision

import androidx.compose.ui.geometry.Rect
import com.thehub.reader.model.DetectedBubble
import com.thehub.reader.model.DetectedPanel
import com.thehub.reader.model.RawPoint
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Agente de validación cruzada Viñeta <-> Globo <-> OCR <-> Perfil Visual.
 *
 * Se ejecuta DESPUÉS de la extracción de contornos, separación de globos pegados y OCR ML Kit:
 *  1. Desempata viñetas solapadas favoreciendo la que contiene completos más globos con texto.
 *  2. Poda falsas viñetas de confianza intermedia sin globos ni OCR (títulos, números, figuras sueltas).
 *  3. Expande viñetas o crea marcos sintéticos para que ningún globo verificado quede huérfano.
 */
object CrossAgentValidator {

    private data class ScoredPanel(
        val panel: DetectedPanel,
        val confidence: Float
    )

    fun validate(
        panels: List<DetectedPanel>,
        panelConfidences: List<Float>,
        bubbles: List<DetectedBubble>,
        visualProfile: ComicVisualProfile,
        isRtl: Boolean
    ): List<DetectedPanel> {
        if (panels.isEmpty() && bubbles.isEmpty()) return emptyList()

        val initial = panels.mapIndexed { idx, p ->
            ScoredPanel(
                panel = p,
                confidence = panelConfidences.getOrElse(idx) { 0.75f }
            )
        }.toMutableList()

        val deduplicated = deduplicatePanelsByBubbleCoverage(initial, bubbles).toMutableList()
        val pruned = pruneContentlessFalsePanels(deduplicated, bubbles, visualProfile).toMutableList()
        val anchored = anchorOrphanBubblesToPanels(pruned, bubbles, isRtl)

        return anchored.mapIndexed { idx, sp ->
            sp.panel.copy(id = idx + 1)
        }
    }

    private fun deduplicatePanelsByBubbleCoverage(
        panels: List<ScoredPanel>,
        bubbles: List<DetectedBubble>
    ): List<ScoredPanel> {
        if (panels.size <= 1) return panels

        val ranked = panels.sortedWith(
            compareByDescending<ScoredPanel> { sp ->
                countVerifiedBubblesInside(sp.panel.bounds, bubbles, ocrOnly = true)
            }.thenByDescending { sp ->
                countVerifiedBubblesInside(sp.panel.bounds, bubbles, ocrOnly = false)
            }.thenByDescending { sp ->
                sp.confidence
            }.thenByDescending { sp ->
                sp.panel.bounds.width * sp.panel.bounds.height
            }
        )

        val kept = mutableListOf<ScoredPanel>()
        for (cand in ranked) {
            val r = cand.panel.bounds
            val duplicate = kept.any { existing ->
                val er = existing.panel.bounds
                iou(r, er) >= 0.42f ||
                    containment(r, er) >= 0.72f ||
                    containment(er, r) >= 0.72f
            }
            if (!duplicate) kept.add(cand)
        }
        return kept
    }

    private fun pruneContentlessFalsePanels(
        panels: List<ScoredPanel>,
        bubbles: List<DetectedBubble>,
        visualProfile: ComicVisualProfile
    ): List<ScoredPanel> {
        if (panels.isEmpty()) return panels

        val minSilentConfidence = if (visualProfile.colorMode == ComicColorMode.BW_INK) 0.66f else 0.70f

        return panels.filter { sp ->
            val r = sp.panel.bounds
            val area = r.width * r.height
            val bubbleCount = countVerifiedBubblesInside(r, bubbles, ocrOnly = false)
            if (bubbleCount > 0) return@filter true

            val isHeaderStrip = r.top < 0.13f && r.height < 0.17f && sp.confidence < 0.82f
            if (isHeaderStrip) return@filter false

            sp.confidence >= minSilentConfidence && area >= 0.10f
        }
    }

    private fun anchorOrphanBubblesToPanels(
        panels: MutableList<ScoredPanel>,
        bubbles: List<DetectedBubble>,
        isRtl: Boolean
    ): List<ScoredPanel> {
        if (bubbles.isEmpty()) return panels

        val verifiedBubbles = bubbles
            .filter { it.ocrText != null || it.confidence >= 0.72f }
            .sortedWith(
                compareBy<DetectedBubble> { it.bounds.top }
                    .thenBy { if (isRtl) -it.bounds.right else it.bounds.left }
            )

        val unanchored = mutableListOf<DetectedBubble>()
        val pad = 0.012f

        for (bubble in verifiedBubbles) {
            val covered = panels.any { sp ->
                containment(bubble.bounds, sp.panel.bounds) >= 0.55f
            }
            if (covered) continue

            var bestIdx = -1
            var bestDist = 0.16f
            for (idx in panels.indices) {
                val pr = panels[idx].panel.bounds
                val dist = rectDistance(bubble.bounds, pr)
                if (dist > bestDist) continue

                val expanded = unionClamped(pr, bubble.bounds, pad)
                val collides = panels.indices.any { otherIdx ->
                    otherIdx != idx && (
                        containment(expanded, panels[otherIdx].panel.bounds) > 0.08f ||
                            containment(panels[otherIdx].panel.bounds, expanded) > 0.08f
                        )
                }
                if (!collides) {
                    bestDist = dist
                    bestIdx = idx
                }
            }

            if (bestIdx != -1) {
                val target = panels[bestIdx]
                val expanded = unionClamped(target.panel.bounds, bubble.bounds, pad)
                panels[bestIdx] = target.copy(
                    panel = target.panel.copy(
                        bounds = expanded,
                        polygon = expanded.toQuadPolygon()
                    )
                )
            } else {
                unanchored.add(bubble)
            }
        }

        if (unanchored.isNotEmpty() && panels.isNotEmpty()) {
            val clusters = clusterNearbyBubbles(unanchored, maxGap = 0.08f)
            for (cluster in clusters) {
                var box = cluster.first().bounds
                for (b in cluster.drop(1)) {
                    box = unionClamped(box, b.bounds, 0f)
                }
                val framed = Rect(
                    left = (box.left - 0.035f).coerceIn(0f, 1f),
                    top = (box.top - 0.035f).coerceIn(0f, 1f),
                    right = (box.right + 0.035f).coerceIn(0f, 1f),
                    bottom = (box.bottom + 0.035f).coerceIn(0f, 1f)
                )
                panels.add(
                    ScoredPanel(
                        panel = DetectedPanel(
                            id = panels.size + 1,
                            bounds = framed,
                            polygon = framed.toQuadPolygon()
                        ),
                        confidence = 0.75f
                    )
                )
            }
        }

        return panels
    }

    private fun clusterNearbyBubbles(
        bubbles: List<DetectedBubble>,
        maxGap: Float
    ): List<List<DetectedBubble>> {
        val clusters = mutableListOf<MutableList<DetectedBubble>>()
        for (b in bubbles) {
            val target = clusters.firstOrNull { cluster ->
                cluster.any { existing -> rectDistance(existing.bounds, b.bounds) <= maxGap }
            }
            if (target != null) {
                target.add(b)
            } else {
                clusters.add(mutableListOf(b))
            }
        }
        return clusters
    }

    private fun countVerifiedBubblesInside(
        panelBounds: Rect,
        bubbles: List<DetectedBubble>,
        ocrOnly: Boolean
    ): Int = bubbles.count { b ->
        (!ocrOnly || b.ocrText != null) && containment(b.bounds, panelBounds) >= 0.50f
    }

    private fun unionClamped(a: Rect, b: Rect, pad: Float): Rect = Rect(
        left = (min(a.left, b.left) - pad).coerceIn(0f, 1f),
        top = (min(a.top, b.top) - pad).coerceIn(0f, 1f),
        right = (max(a.right, b.right) + pad).coerceIn(0f, 1f),
        bottom = (max(a.bottom, b.bottom) + pad).coerceIn(0f, 1f)
    )

    private fun containment(inner: Rect, outer: Rect): Float {
        val innerArea = inner.width * inner.height
        if (innerArea <= 1e-6f) return 0f
        val w = max(0f, min(inner.right, outer.right) - max(inner.left, outer.left))
        val h = max(0f, min(inner.bottom, outer.bottom) - max(inner.top, outer.top))
        return (w * h) / innerArea
    }

    private fun iou(a: Rect, b: Rect): Float {
        val w = max(0f, min(a.right, b.right) - max(a.left, b.left))
        val h = max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
        val inter = w * h
        val union = a.width * a.height + b.width * b.height - inter
        return if (union <= 1e-6f) 0f else inter / union
    }

    private fun rectDistance(a: Rect, b: Rect): Float {
        val dx = max(0f, max(a.left, b.left) - min(a.right, b.right))
        val dy = max(0f, max(a.top, b.top) - min(a.bottom, b.bottom))
        return hypot(dx, dy)
    }

    private fun Rect.toQuadPolygon(): List<RawPoint> = listOf(
        RawPoint(left, top),
        RawPoint(right, top),
        RawPoint(right, bottom),
        RawPoint(left, bottom)
    )
}
