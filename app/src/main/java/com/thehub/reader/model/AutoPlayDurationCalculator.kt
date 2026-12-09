package com.thehub.reader.model

/**
 * Patrón Strategy (GoF Cap. 5):
 * Separa el algoritmo de estimación de tiempo de lectura según el tipo de paso y la disponibilidad
 * de texto reconocido por OCR frente a estimación geométrica por área.
 */
fun interface AutoPlayDurationStrategy {
    fun estimateBaseDurationMs(step: CameraStep): Long
}

object OcrWordCountDurationStrategy : AutoPlayDurationStrategy {
    private const val BASE_BUBBLE_MS = 1_100L
    private const val MS_PER_WORD = 260L
    private const val MIN_BUBBLE_MS = 1_500L
    private const val MAX_BUBBLE_MS = 8_500L
    private val WHITESPACE_REGEX = Regex("\\s+")

    override fun estimateBaseDurationMs(step: CameraStep): Long {
        val bubble = step as? CameraStep.BubbleZoom ?: return MIN_BUBBLE_MS
        val cleanText = bubble.ocrText?.trim().orEmpty()
        val words = if (cleanText.isEmpty()) 1 else cleanText.split(WHITESPACE_REGEX).size.coerceAtLeast(1)
        return (BASE_BUBBLE_MS + words * MS_PER_WORD).coerceIn(MIN_BUBBLE_MS, MAX_BUBBLE_MS)
    }
}

object GeometricAreaDurationStrategy : AutoPlayDurationStrategy {
    private const val BASE_BUBBLE_MS = 1_100L
    private const val MS_PER_WORD = 260L
    private const val MIN_BUBBLE_MS = 1_500L
    private const val MAX_BUBBLE_MS = 8_500L

    override fun estimateBaseDurationMs(step: CameraStep): Long {
        val bubble = step as? CameraStep.BubbleZoom ?: return MIN_BUBBLE_MS
        val relativeArea = (bubble.normalizedBounds.width * bubble.normalizedBounds.height)
            .coerceIn(0.005f, 0.25f)
        val estimatedWords = (relativeArea * 120f).toInt().coerceIn(1, 25)
        return (BASE_BUBBLE_MS + estimatedWords * MS_PER_WORD).coerceIn(MIN_BUBBLE_MS, MAX_BUBBLE_MS)
    }
}

object AutoPlayDurationCalculator {

    private const val PANEL_WITH_BUBBLES_MS = 1_600L
    private const val SILENT_PANEL_MS = 3_200L
    private const val COVER_OR_FULL_PAGE_MS = 2_400L

    var bubbleStrategySelector: (CameraStep.BubbleZoom) -> AutoPlayDurationStrategy = { bubble ->
        if (!bubble.ocrText.isNullOrBlank()) {
            OcrWordCountDurationStrategy
        } else {
            GeometricAreaDurationStrategy
        }
    }

    fun calculateDurationMs(step: CameraStep, speed: AutoPlaySpeed): Long {
        val rawMs = when (step) {
            is CameraStep.FullPage -> COVER_OR_FULL_PAGE_MS
            is CameraStep.PanelFocus -> if (step.hasBubbles) PANEL_WITH_BUBBLES_MS else SILENT_PANEL_MS
            is CameraStep.BubbleZoom -> bubbleStrategySelector(step).estimateBaseDurationMs(step)
        }
        return (rawMs / speed.multiplier).toLong().coerceAtLeast(800L)
    }
}
