package com.latiendita.vision.postprocess

import android.graphics.RectF

/**
 * Segunda pasada selectiva sobre viñetas que quedaron sin diálogos ("mudas"):
 * recupera globos o cartelas descartados por confianza intermedia (0.25f..0.45f)
 * validándolos con un filtro OCR relajado para pensamientos breves.
 */
object SilentPanelBubbleRescuer {

    suspend fun rescueSuspend(
        refined: RefinedPageDetections,
        rawPreFilterDetections: List<DetectionBox>,
        runOcrOnCrop: suspend (RectF) -> String
    ): RefinedPageDetections {
        val updatedBubbles = refined.bubbles.toMutableList()
        val silentPanels = findSilentPanels(refined.panels, updatedBubbles)

        for (panel in silentPanels) {
            val lowConfCandidates = findLowConfidenceCandidates(panel.rect, rawPreFilterDetections)
            for (candidate in lowConfCandidates) {
                val text = runOcrOnCrop(candidate.rect)
                if (isValidShortThoughtText(text)) {
                    updatedBubbles.add(candidate)
                }
            }
        }

        return refined.copy(bubbles = updatedBubbles)
    }

    fun rescueBlocking(
        refined: RefinedPageDetections,
        rawPreFilterDetections: List<DetectionBox>,
        runOcrOnCrop: (RectF) -> String
    ): RefinedPageDetections {
        val updatedBubbles = refined.bubbles.toMutableList()
        val silentPanels = findSilentPanels(refined.panels, updatedBubbles)

        for (panel in silentPanels) {
            val lowConfCandidates = findLowConfidenceCandidates(panel.rect, rawPreFilterDetections)
            for (candidate in lowConfCandidates) {
                val text = runOcrOnCrop(candidate.rect)
                if (isValidShortThoughtText(text)) {
                    updatedBubbles.add(candidate)
                }
            }
        }

        return refined.copy(bubbles = updatedBubbles)
    }

    private fun findSilentPanels(
        panels: List<DetectionBox>,
        bubbles: List<DetectionBox>
    ): List<DetectionBox> =
        panels.filter { panel ->
            bubbles.none { bubble ->
                ComicDetectionRefiner.containmentRatio(bubble.rect, panel.rect) >= 0.50f
            }
        }

    private fun findLowConfidenceCandidates(
        panelRect: RectF,
        rawPreFilterDetections: List<DetectionBox>
    ): List<DetectionBox> =
        rawPreFilterDetections.filter { raw ->
            raw.label == "bubble" &&
                raw.score in 0.25f..0.45f &&
                panelRect.contains(raw.rect.centerX(), raw.rect.centerY())
        }

    /**
     * Filtro OCR relajado exclusivo para rescate en viñetas sin diálogos:
     * acepta pensamientos breves ("¿Qué?", "No...", "¡Ya!") sin abrir la puerta
     * a tramas o dientes (que no producen letras combinadas con signos expresivos).
     */
    fun isValidShortThoughtText(rawText: String): Boolean {
        val clean = rawText.trim()
        val alphaNumCount = clean.count { it.isLetterOrDigit() }
        val hasExpressivePunctuation = clean.any { it == '?' || it == '¿' || it == '!' || it == '¡' }

        return alphaNumCount >= 2 || (alphaNumCount >= 1 && hasExpressivePunctuation)
    }
}
