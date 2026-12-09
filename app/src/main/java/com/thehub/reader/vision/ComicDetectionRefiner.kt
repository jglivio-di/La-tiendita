package com.latiendita.vision.postprocess

import android.graphics.RectF
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Representa una caja delimitadora normalizada o en coordenadas de página
 * proveniente del ensamble WBF (Weighted Boxes Fusion).
 */
data class DetectionBox(
    val rect: RectF,
    val label: String, // "panel" | "bubble"
    val score: Float
)

data class RefinedPageDetections(
    val panels: List<DetectionBox>,
    val bubbles: List<DetectionBox>
)

/**
 * Refinador espacial post-WBF para el pipeline de visión de La Tiendita.
 *
 * Resuelve:
 * 1. Cartelas y pensamientos en recuadros rectangulares clasificados erróneamente como "panel".
 * 2. Viñetas fragmentadas por columnas, sombras o líneas internas sin calle (gutter) real.
 * 3. Viñetas recortadas parcialmente que dejan globos flotantes afuera en espacio blanco.
 * 4. Tiras estrechas residuales sin diálogos que provocan zooms innecesarios a fondo vacío.
 */
object ComicDetectionRefiner {

    fun refine(
        wbfDetections: List<DetectionBox>,
        pageWidth: Float,
        pageHeight: Float,
        isRtl: Boolean
    ): RefinedPageDetections {
        // 1. Promover cartelas/pensamientos cuadrados antes de suprimir duplicados anidados
        val reclassified = promoteSquareCaptions(wbfDetections)

        // 2. Supresión de duplicados anidados por clase (ya con cartelas a salvo como "bubble")
        val panels = suppressNestedDuplicates(
            reclassified.filter { it.label == "panel" },
            containmentThreshold = 0.85f
        ).toMutableList()

        val bubbles = suppressNestedDuplicates(
            reclassified.filter { it.label == "bubble" },
            containmentThreshold = 0.85f
        ).toMutableList()

        // 3. Unir viñetas partidas por líneas internas sin calle real
        mergeFragmentedPanels(panels, bubbles, pageWidth, pageHeight)

        // 4. Expandir viñetas parciales para abarcar globos huérfanos cercanos
        expandPanelsForOrphanBubbles(panels, bubbles, pageWidth, pageHeight, isRtl)

        // 5. Absorber o descartar franjas estrechas de fondo vacío sin texto
        cleanupEmptySliverPanels(panels, bubbles, pageWidth, pageHeight)

        return RefinedPageDetections(panels = panels, bubbles = bubbles)
    }

    /**
     * Si una detección etiquetada como "panel" está contenida (>= 80%) dentro de otro panel
     * y ocupa <= 35% de su área, se trata como cartela o pensamiento cuadrado ("bubble").
     */
    private fun promoteSquareCaptions(detections: List<DetectionBox>): List<DetectionBox> {
        val panels = detections.filter { it.label == "panel" }
        return detections.map { det ->
            if (det.label != "panel") return@map det

            val detArea = det.rect.area()
            if (detArea <= 0f) return@map det

            val isInnerCaption = panels.any { outer ->
                outer !== det &&
                    outer.rect.area() > detArea &&
                    containmentRatio(inner = det.rect, outer = outer.rect) >= 0.80f &&
                    (detArea / outer.rect.area()) <= 0.35f
            }

            if (isInnerCaption) {
                det.copy(label = "bubble", score = max(det.score, 0.55f))
            } else {
                det
            }
        }
    }

    private fun suppressNestedDuplicates(
        items: List<DetectionBox>,
        containmentThreshold: Float
    ): List<DetectionBox> {
        val sorted = items.sortedByDescending { it.score }
        val kept = mutableListOf<DetectionBox>()

        for (candidate in sorted) {
            val isDuplicate = kept.any { existing ->
                containmentRatio(candidate.rect, existing.rect) >= containmentThreshold ||
                    containmentRatio(existing.rect, candidate.rect) >= containmentThreshold
            }
            if (!isDuplicate) kept.add(candidate)
        }
        return kept
    }

    /**
     * Fusiona dos cajas "panel" alineadas y pegadas (sin calle real) cuando al menos una
     * no contiene globos (típico corte por columna, marco de puerta o bloque de sombra).
     */
    private fun mergeFragmentedPanels(
        panels: MutableList<DetectionBox>,
        bubbles: List<DetectionBox>,
        pageWidth: Float,
        pageHeight: Float
    ) {
        val pageArea = pageWidth * pageHeight
        var mergedAny: Boolean

        do {
            mergedAny = false
            outerLoop@ for (i in 0 until panels.size) {
                for (j in i + 1 until panels.size) {
                    val a = panels[i]
                    val b = panels[j]

                    val aBubbles = countBubblesInside(a.rect, bubbles, minIoA = 0.50f)
                    val bBubbles = countBubblesInside(b.rect, bubbles, minIoA = 0.50f)
                    if (aBubbles > 0 && bBubbles > 0) continue

                    val horizontalNeighbors =
                        axisOverlapRatio(a.rect.top, a.rect.bottom, b.rect.top, b.rect.bottom) >= 0.85f &&
                            axisGap(a.rect.left, a.rect.right, b.rect.left, b.rect.right) <= pageWidth * 0.02f

                    val verticalNeighbors =
                        axisOverlapRatio(a.rect.left, a.rect.right, b.rect.left, b.rect.right) >= 0.85f &&
                            axisGap(a.rect.top, a.rect.bottom, b.rect.top, b.rect.bottom) <= pageHeight * 0.02f

                    if (horizontalNeighbors || verticalNeighbors) {
                        val unionRect = RectF(a.rect).apply { union(b.rect) }
                        if (unionRect.area() <= pageArea * 0.88f &&
                            !collidesWithOtherPanels(unionRect, panels, ignoreIndices = setOf(i, j))
                        ) {
                            panels[i] = DetectionBox(unionRect, "panel", max(a.score, b.score))
                            panels.removeAt(j)
                            mergedAny = true
                            break@outerLoop
                        }
                    }
                }
            }
        } while (mergedAny)
    }

    /**
     * Expande el RectF de la viñeta más cercana para incluir globos huérfanos que quedaron
     * en espacio blanco fuera del bloque de dibujo principal.
     */
    private fun expandPanelsForOrphanBubbles(
        panels: MutableList<DetectionBox>,
        bubbles: List<DetectionBox>,
        pageWidth: Float,
        pageHeight: Float,
        isRtl: Boolean
    ) {
        if (panels.isEmpty()) return
        val maxSearchDist = hypot(pageWidth, pageHeight) * 0.14f
        val padding = min(pageWidth, pageHeight) * 0.01f

        val orphanBubbles = bubbles
            .filter { bubble ->
                panels.none { panel -> containmentRatio(bubble.rect, panel.rect) >= 0.50f }
            }
            .sortedWith(
                compareBy<DetectionBox> { it.rect.top }
                    .thenBy { if (isRtl) -it.rect.right else it.rect.left }
            )

        for (orphan in orphanBubbles) {
            var bestIdx = -1
            var bestScore = Float.MAX_VALUE

            for (idx in panels.indices) {
                val panelRect = panels[idx].rect
                val dist = rectDistance(orphan.rect, panelRect)
                if (dist > maxSearchDist) continue

                val expanded = RectF(panelRect).apply {
                    union(orphan.rect)
                    inset(-padding, -padding)
                    intersect(0f, 0f, pageWidth, pageHeight)
                }

                if (!collidesWithOtherPanels(expanded, panels, ignoreIndices = setOf(idx))) {
                    val alignedBonus = if (
                        axisOverlapRatio(orphan.rect.top, orphan.rect.bottom, panelRect.top, panelRect.bottom) > 0.3f ||
                        axisOverlapRatio(orphan.rect.left, orphan.rect.right, panelRect.left, panelRect.right) > 0.3f
                    ) 0.65f else 1.0f

                    val weightedDist = dist * alignedBonus
                    if (weightedDist < bestScore) {
                        bestScore = weightedDist
                        bestIdx = idx
                    }
                }
            }

            if (bestIdx != -1) {
                val target = panels[bestIdx]
                val expanded = RectF(target.rect).apply {
                    union(orphan.rect)
                    inset(-padding, -padding)
                    intersect(0f, 0f, pageWidth, pageHeight)
                }
                panels[bestIdx] = target.copy(rect = expanded)
            }
        }
    }

    /**
     * Fusiona o descarta viñetas residuales sin globos muy pequeñas (< 8% página)
     * o extremadamente alargadas para evitar zooms a recortes vacíos.
     */
    private fun cleanupEmptySliverPanels(
        panels: MutableList<DetectionBox>,
        bubbles: List<DetectionBox>,
        pageWidth: Float,
        pageHeight: Float
    ) {
        if (panels.size <= 1) return
        val pageArea = pageWidth * pageHeight
        val maxAttachDist = max(pageWidth, pageHeight) * 0.04f

        val iterator = panels.listIterator()
        while (iterator.hasNext()) {
            val currentIdx = iterator.nextIndex()
            val current = iterator.next()

            if (countBubblesInside(current.rect, bubbles, minIoA = 0.40f) > 0) continue

            val areaRatio = current.rect.area() / pageArea
            val aspect = if (current.rect.height() > 0f) current.rect.width() / current.rect.height() else 1f
            val isSliver = areaRatio < 0.08f || aspect > 4.5f || aspect < 0.22f

            if (!isSliver) continue

            val neighborIdx = panels.indices
                .filter { it != currentIdx }
                .minByOrNull { rectDistance(current.rect, panels[it].rect) }

            if (neighborIdx != null && rectDistance(current.rect, panels[neighborIdx].rect) <= maxAttachDist) {
                val merged = RectF(panels[neighborIdx].rect).apply { union(current.rect) }
                if (!collidesWithOtherPanels(merged, panels, ignoreIndices = setOf(currentIdx, neighborIdx))) {
                    panels[neighborIdx] = panels[neighborIdx].copy(rect = merged)
                    iterator.remove()
                }
            } else if (areaRatio < 0.04f) {
                iterator.remove()
            }
        }
    }

    // --- Utilidades geométricas ---

    fun containmentRatio(inner: RectF, outer: RectF): Float {
        val innerArea = inner.area()
        if (innerArea <= 0f) return 0f
        val left = max(inner.left, outer.left)
        val top = max(inner.top, outer.top)
        val right = min(inner.right, outer.right)
        val bottom = min(inner.bottom, outer.bottom)
        val interArea = max(0f, right - left) * max(0f, bottom - top)
        return interArea / innerArea
    }

    private fun countBubblesInside(panelRect: RectF, bubbles: List<DetectionBox>, minIoA: Float): Int =
        bubbles.count { containmentRatio(it.rect, panelRect) >= minIoA }

    private fun collidesWithOtherPanels(
        candidate: RectF,
        panels: List<DetectionBox>,
        ignoreIndices: Set<Int>
    ): Boolean {
        for (idx in panels.indices) {
            if (idx in ignoreIndices) continue
            val other = panels[idx].rect
            if (containmentRatio(candidate, other) > 0.05f || containmentRatio(other, candidate) > 0.05f) {
                return true
            }
        }
        return false
    }

    private fun axisOverlapRatio(a1: Float, a2: Float, b1: Float, b2: Float): Float {
        val overlap = max(0f, min(a2, b2) - max(a1, b1))
        val minLen = min(a2 - a1, b2 - b1)
        return if (minLen > 0f) overlap / minLen else 0f
    }

    private fun axisGap(a1: Float, a2: Float, b1: Float, b2: Float): Float =
        max(0f, max(a1, b1) - min(a2, b2))

    private fun rectDistance(a: RectF, b: RectF): Float {
        val dx = axisGap(a.left, a.right, b.left, b.right)
        val dy = axisGap(a.top, a.bottom, b.top, b.bottom)
        return hypot(dx, dy)
    }

    private fun RectF.area(): Float = max(0f, width()) * max(0f, height())
}
