package com.thehub.reader.model

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import com.thehub.reader.render.HighResPatch
import com.thehub.reader.vision.ComicVisualProfile

enum class ReadingDirection { LTR, RTL }

enum class ViewStyleMode(val label: String) {
    GUIDED("Guiado"),
    PANELS_ONLY("Viñetas"),
    FULL_PAGE("Página"),
    WEBTOON("Webtoon");

    fun next(): ViewStyleMode = when (this) {
        GUIDED -> PANELS_ONLY
        PANELS_ONLY -> FULL_PAGE
        FULL_PAGE -> WEBTOON
        WEBTOON -> GUIDED
    }
}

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

data class ReaderSettings(
    val dimIntensity: Float = 0.45f,
    val blurRadiusDp: Float = 9f,
    val defaultAutoPlaySpeed: AutoPlaySpeed = AutoPlaySpeed.NORMAL,
    val bubbleMaxZoom: Float = 2.15f,
    /** Valor < 0f usa el brillo automático/del sistema; 0.05f..1.0f fija brillo propio del lector. */
    val readerBrightness: Float = -1f,
    val reduceMotion: Boolean = false,
    /** Separación vertical entre páginas en modo Webtoon (0 dp = tira continua sin cortes). */
    val webtoonPageGapDp: Float = 0f,
    /** Fondo adaptativo, micro-paneo y barras ocultas durante la lectura (estilo motion manga). */
    val immersiveMode: Boolean = true
)

enum class AppScreen { LIBRARY, READER }

data class LibraryComicEntry(
    val id: String,
    val uriString: String,
    val title: String,
    val coverPath: String?,
    val totalPages: Int,
    val lastPage: Int,
    val lastReadAt: Long,
    val direction: ReadingDirection,
    val formatLabel: String = "CBZ"
) {
    val progressFraction: Float
        get() = if (totalPages <= 1) 1f else ((lastPage + 1).toFloat() / totalPages.toFloat()).coerceIn(0f, 1f)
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
    val rootComponent: PageRootComponent? = null
)

sealed interface CameraStep {
    val index: Int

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
    val activeScreen: AppScreen = AppScreen.LIBRARY,
    val libraryComics: List<LibraryComicEntry> = emptyList(),
    val isOpeningComic: Boolean = false,
    val openingStatusText: String? = null,
    val comicTitle: String = "",
    val pageIndex: Int = 0,
    val totalPages: Int = 1,
    val pageBitmap: ImageBitmap? = null,
    val highResPatch: HighResPatch? = null,
    val scrubberPreviewPage: Int? = null,
    val scrubberPreviewBitmap: ImageBitmap? = null,
    val isLoadingPage: Boolean = false,
    val direction: ReadingDirection = ReadingDirection.LTR,
    val visualProfile: ComicVisualProfile = ComicVisualProfile.DEFAULT,
    val viewMode: ViewStyleMode = ViewStyleMode.GUIDED,
    val steps: List<CameraStep> = listOf(CameraStep.FullPage),
    val currentStepIndex: Int = 0,
    val mode: ReaderMode = ReaderMode.Guided,
    val isPeekingFullPage: Boolean = false,
    val showHud: Boolean = false,
    val showDebugOverlay: Boolean = false,
    val showGestureHint: Boolean = false,
    val errorMessage: String? = null,
    val settings: ReaderSettings = ReaderSettings()
) {
    val reduceMotion: Boolean
        get() = settings.reduceMotion

    val currentStep: CameraStep
        get() = if (isPeekingFullPage) CameraStep.FullPage else steps.getOrElse(currentStepIndex) { CameraStep.FullPage }

    val hasMultipleSteps: Boolean
        get() = steps.size > 1
}
