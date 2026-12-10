package com.thehub.reader.vision

import android.graphics.RectF

object SilentPanelBubbleRescuer {
    suspend fun rescueSuspend(
        refined: RefinedPageDetections,
        rawPreFilterDetections: List<DetectionBox>,
        runOcrOnCrop: suspend (RectF) -> String
    ): RefinedPageDetections {
        val out = refined.bubbles.toMutableList()
        for (panel in refined.panels) {
            for (c in findCands(panel.rect, rawPreFilterDetections, out)) {
                if (isValidShortThoughtText(runOcrOnCrop(c.rect))) out.add(c)
            }
        }
        return refined.copy(bubbles = out)
    }

    fun rescueBlocking(
        refined: RefinedPageDetections,
        rawPreFilterDetections: List<DetectionBox>,
        runOcrOnCrop: (RectF) -> String
    ): RefinedPageDetections {
        val out = refined.bubbles.toMutableList()
        for (panel in refined.panels) {
            for (c in findCands(panel.rect, rawPreFilterDetections, out)) {
                if (isValidShortThoughtText(runOcrOnCrop(c.rect))) out.add(c)
            }
        }
        return refined.copy(bubbles = out)
    }

    private fun findCands(
        panelRect: RectF,
        raw: List<DetectionBox>,
        existing: List<DetectionBox>
    ): List<DetectionBox> = raw.filter { d ->
        d.label == "bubble" && d.score in 0.22f..0.45f &&
            panelRect.contains(d.rect.centerX(), d.rect.centerY()) &&
            existing.none { ex ->
                ComicDetectionRefiner.containmentRatio(d.rect, ex.rect) >= 0.45f ||
                    ComicDetectionRefiner.containmentRatio(ex.rect, d.rect) >= 0.45f
            }
    }

    fun isValidShortThoughtText(rawText: String): Boolean {
        val clean = rawText.trim()
        val alnum = clean.filter { it.isLetterOrDigit() }
        if (alnum.length >= 3) return true
        val latin = alnum.count { it.code < 0x0370 && it.isLetter() }
        if (latin >= 2) return true
        val punc = clean.any { it == '?' || it == '¿' || it == '!' || it == '¡' }
        return latin >= 1 && punc
    }
}
