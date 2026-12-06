package com.thehub.reader.model

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import com.thehub.reader.render.HighResPatch

enum class ReadingDirection { LTR, RTL }

enum class AutoPlaySpeed(val multiplier: Float, val label: String) {
    SLOW(0.75f, "0.75x"),
    NORMAL(1.0f, "1.0x"),
    FAST(1.35f, "1.35x");

    fun next(): AutoPlaySpeed = when (this) {
        SLOW -> NORMAL
        NORMAL -> FAST
        FAST -> SLOW
    }
}

data class RawPoint(val x: Float, val y: Float)

data class DetectedPanel(
    val id: Int,
    val bounds: Rect,
    val polygon: List<RawPoint>
)

data class DetectedBubble(
    val id: Int,
    val bounds: Rect,
    val polygon: List<RawPoint>,
    val ocrText: String? = null,
    val confidence: Float = 1f
)

data class OrderedBubble(
    val bubble: DetectedBubble,
    val panelId: Int,
    val orderInPanel: Int
)

data class OrderedPageLayout(
    val panels: List<DetectedPanel>,
    val bubblesByPanel: Map<Int, List<OrderedBubble>>,
    val halves: List<HalfLayout> = emptyList()
)

/** Mitad de una página doble: su recuadro (normalizado) y las viñetas que contiene, en orden. */
data class HalfLayout(val bounds: Rect, val panelIds: List<Int>)

sealed interface CameraStep {
    val index: Int

    /** Mitad de una página doble (spread) ya dividida: la cámara encuadra solo esa mitad. */
    data class HalfPage(override val index: Int, val normalizedBounds: Rect) : CameraStep

    data object FullPage : CameraStep {
        override val index: Int = 0
    }

    data class PanelFocus(
        override val index: Int,
        val panelId: Int,
        val normalizedBounds: Rect,
        val normalizedPolygon: List<RawPoint>,
        val hasBubbles: Boolean
    ) : CameraStep

    data class BubbleZoom(
        override val index: Int,
        val panelId: Int,
        val bubbleId: Int,
        val normalizedBounds: Rect,
        val normalizedPolygon: List<RawPoint>,
        val ocrText: String? = null
    ) : CameraStep
}

data class ManualCameraTransform(
    val zoom: Float = 1f,
    val pan: Offset = Offset.Zero
)

sealed interface ReaderMode {
    data object Guided : ReaderMode
    data class FreePinchPaused(val manualTransform: ManualCameraTransform) : ReaderMode
    data class AutoPlay(
        val speed: AutoPlaySpeed = AutoPlaySpeed.NORMAL,
        val progress: Float = 0f,
        val remainingMillis: Long = 0L
    ) : ReaderMode
}

data class PageReaderUiState(
    val comicTitle: String = "",
    val pageIndex: Int = 0,
    val totalPages: Int = 1,
    val pageBitmap: ImageBitmap? = null,
    val highResPatch: HighResPatch? = null,
    val isLoadingPage: Boolean = false,
    val direction: ReadingDirection = ReadingDirection.LTR,
    val steps: List<CameraStep> = listOf(CameraStep.FullPage),
    val currentStepIndex: Int = 0,
    val mode: ReaderMode = ReaderMode.Guided,
    val showHud: Boolean = false,
    val showDebugOverlay: Boolean = false,
    val errorMessage: String? = null,
    val reduceMotion: Boolean = false,
    val splitSpreads: Boolean = true
) {
    val currentStep: CameraStep
        get() = steps.getOrElse(currentStepIndex) { CameraStep.FullPage }

    val hasMultipleSteps: Boolean
        get() = steps.size > 1
}
