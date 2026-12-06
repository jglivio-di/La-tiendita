package com.thehub.reader.model

object AutoPlayDurationCalculator {

    private const val BASE_BUBBLE_MS = 1_100L
    private const val MS_PER_WORD = 260L
    private const val MIN_BUBBLE_MS = 1_500L
    private const val MAX_BUBBLE_MS = 8_500L

    private const val PANEL_WITH_BUBBLES_MS = 1_600L
    private const val SILENT_PANEL_MS = 3_200L
    private const val COVER_OR_FULL_PAGE_MS = 2_400L

    fun calculateDurationMs(step: CameraStep, speed: AutoPlaySpeed): Long {
        val rawMs = when (step) {
            is CameraStep.FullPage -> COVER_OR_FULL_PAGE_MS
            is CameraStep.HalfPage -> COVER_OR_FULL_PAGE_MS

            is CameraStep.PanelFocus -> {
                if (step.hasBubbles) PANEL_WITH_BUBBLES_MS else SILENT_PANEL_MS
            }

            is CameraStep.BubbleZoom -> {
                val wordCount = estimateWords(step)
                (BASE_BUBBLE_MS + wordCount * MS_PER_WORD)
                    .coerceIn(MIN_BUBBLE_MS, MAX_BUBBLE_MS)
            }
        }
        return (rawMs / speed.multiplier).toLong().coerceAtLeast(800L)
    }

    private fun estimateWords(step: CameraStep.BubbleZoom): Int {
        val cleanText = step.ocrText?.trim().orEmpty()
        if (cleanText.isNotEmpty()) {
            return cleanText.split(Regex("\\s+")).size.coerceAtLeast(1)
        }
        val relativeArea = (step.normalizedBounds.width * step.normalizedBounds.height)
            .coerceIn(0.005f, 0.25f)
        return (relativeArea * 120f).toInt().coerceIn(1, 25)
    }
}
