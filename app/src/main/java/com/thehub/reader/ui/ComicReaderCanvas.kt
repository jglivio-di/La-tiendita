package com.thehub.reader.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateOffsetAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import com.thehub.reader.model.AutoPlayDurationCalculator
import com.thehub.reader.model.CameraStep
import com.thehub.reader.model.ManualCameraTransform
import com.thehub.reader.model.PageReaderUiState
import com.thehub.reader.model.RawPoint
import com.thehub.reader.model.ReaderMode
import kotlinx.coroutines.delay
import kotlin.math.min

fun computeFitImageRect(
    containerSize: Size,
    imageSize: Size
): Rect {
    if (containerSize.width <= 0f || containerSize.height <= 0f ||
        imageSize.width <= 0f || imageSize.height <= 0f
    ) {
        return Rect.Zero
    }

    val scale = min(
        containerSize.width / imageSize.width,
        containerSize.height / imageSize.height
    )

    val fittedWidth = imageSize.width * scale
    val fittedHeight = imageSize.height * scale

    val left = (containerSize.width - fittedWidth) / 2f
    val top = (containerSize.height - fittedHeight) / 2f

    return Rect(
        left = left,
        top = top,
        right = left + fittedWidth,
        bottom = top + fittedHeight
    )
}

fun Rect.toContainerRect(imageRect: Rect): Rect {
    if (imageRect.isEmpty) return Rect.Zero
    return Rect(
        left = imageRect.left + left * imageRect.width,
        top = imageRect.top + top * imageRect.height,
        right = imageRect.left + right * imageRect.width,
        bottom = imageRect.top + bottom * imageRect.height
    )
}

fun List<RawPoint>.toContainerPath(
    imageRect: Rect,
    expandRatio: Float = 0.04f
): Path {
    val path = Path()
    if (imageRect.isEmpty || size < 3) return path

    val cx = map { it.x }.average().toFloat()
    val cy = map { it.y }.average().toFloat()
    val factor = 1f + expandRatio

    forEachIndexed { index, pt ->
        val nx = (cx + (pt.x - cx) * factor).coerceIn(0f, 1f)
        val ny = (cy + (pt.y - cy) * factor).coerceIn(0f, 1f)
        val px = imageRect.left + nx * imageRect.width
        val py = imageRect.top + ny * imageRect.height

        if (index == 0) path.moveTo(px, py) else path.lineTo(px, py)
    }
    path.close()
    return path
}

fun computeCenteredCameraTransform(
    containerSize: Size,
    imageRect: Rect,
    normalizedTargetBounds: Rect?,
    desiredZoom: Float,
    fillFraction: Float = 0.85f
): Pair<Float, Offset> {
    if (containerSize.width <= 0f || containerSize.height <= 0f ||
        imageRect.isEmpty || normalizedTargetBounds == null
    ) {
        return 1f to Offset.Zero
    }

    val containerCenter = Offset(containerSize.width / 2f, containerSize.height / 2f)
    val targetRect = normalizedTargetBounds.toContainerRect(imageRect)

    val fitScaleX = (containerSize.width * fillFraction) / targetRect.width.coerceAtLeast(1f)
    val fitScaleY = (containerSize.height * fillFraction) / targetRect.height.coerceAtLeast(1f)
    val safeZoom = min(desiredZoom, min(fitScaleX, fitScaleY)).coerceIn(1.1f, 4f)

    val deltaToCenter = containerCenter - targetRect.center
    val pan = Offset(
        x = deltaToCenter.x * safeZoom,
        y = deltaToCenter.y * safeZoom
    )

    // Sin esto, un globo cerca del borde deja bandas negras fuera de la página.
    return safeZoom to clampCameraOffset(pan, safeZoom, containerSize, imageRect, anchor = null)
}

@Composable
fun ComicReaderCanvas(
    pageBitmap: ImageBitmap,
    state: PageReaderUiState,
    onAdvanceStep: () -> Unit,
    onPreviousStep: () -> Unit,
    onToggleHud: () -> Unit,
    onPinchPause: (ManualCameraTransform) -> Unit,
    onResumeFromPinch: (advanceAfterResume: Boolean) -> Unit,
    onAutoPlayTick: (remainingMs: Long, progress: Float) -> Unit,
    modifier: Modifier = Modifier
) {
    var containerSize by remember { mutableStateOf(Size.Zero) }
    var manualScale by remember(state.pageIndex) { mutableFloatStateOf(1f) }
    var manualPan by remember(state.pageIndex) { mutableStateOf(Offset.Zero) }

    val imageSize = remember(pageBitmap) {
        Size(pageBitmap.width.toFloat(), pageBitmap.height.toFloat())
    }
    val imageRect = remember(containerSize, imageSize) {
        computeFitImageRect(containerSize, imageSize)
    }

    // FIX Auto-Play: la key ya NO incluye state.mode completo (cambiaba en cada tick
    // de progreso y reiniciaba el efecto). Solo importan: página, paso, velocidad y si está activo.
    val autoSpeed = (state.mode as? ReaderMode.AutoPlay)?.speed
    val latestOnTick by rememberUpdatedState(onAutoPlayTick)
    val latestOnAdvance by rememberUpdatedState(onAdvanceStep)

    LaunchedEffect(state.pageIndex, state.currentStep, autoSpeed, state.isLoadingPage) {
        val speed = autoSpeed ?: return@LaunchedEffect
        if (state.isLoadingPage) return@LaunchedEffect
        val totalMs = AutoPlayDurationCalculator.calculateDurationMs(state.currentStep, speed)
        val tickMs = 50L
        var elapsed = 0L

        while (elapsed < totalMs) {
            delay(tickMs)
            elapsed += tickMs
            val remaining = (totalMs - elapsed).coerceAtLeast(0L)
            val progress = (elapsed.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f)
            latestOnTick(remaining, progress)
        }
        latestOnAdvance()
    }

    val isPausedByPinch = state.mode is ReaderMode.FreePinchPaused

    val (guidedScale, guidedOffset) = remember(containerSize, imageRect, state.currentStep) {
        when (val step = state.currentStep) {
            CameraStep.FullPage -> 1f to Offset.Zero
            is CameraStep.PanelFocus -> computeCenteredCameraTransform(
                containerSize = containerSize,
                imageRect = imageRect,
                normalizedTargetBounds = step.normalizedBounds,
                desiredZoom = 2.0f,
                fillFraction = 0.88f
            )
            is CameraStep.BubbleZoom -> computeCenteredCameraTransform(
                containerSize = containerSize,
                imageRect = imageRect,
                normalizedTargetBounds = step.normalizedBounds,
                desiredZoom = 2.6f,
                fillFraction = 0.78f
            )
        }
    }

    val rawTargetScale = if (isPausedByPinch) manualScale else guidedScale
    val rawTargetOffset = if (isPausedByPinch) manualPan else guidedOffset

    val animatedScale by animateFloatAsState(
        targetValue = rawTargetScale,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "cameraScale"
    )
    val animatedOffset by animateOffsetAsState(
        targetValue = rawTargetOffset,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "cameraOffset"
    )

    val activeScale = if (isPausedByPinch) manualScale else animatedScale
    val activeOffset = if (isPausedByPinch) manualPan else animatedOffset

    // Estados "siempre actuales" para el detector de gestos. El pointerInput se crea UNA vez
    // (key = Unit) y lee estos valores, así un cambio de modo NO cancela el gesto en curso.
    val modeState = rememberUpdatedState(state.mode)
    val cameraState = rememberUpdatedState(activeScale to activeOffset)
    val containerState = rememberUpdatedState(containerSize)
    val imageRectState = rememberUpdatedState(imageRect)
    val onPinchPauseState = rememberUpdatedState(onPinchPause)
    val tapHandlerState = rememberUpdatedState<(Offset, IntSize) -> Unit> { tapOffset, size ->
        when (modeState.value) {
            is ReaderMode.FreePinchPaused -> {
                manualScale = 1f
                manualPan = Offset.Zero
                onResumeFromPinch(true)
            }
            else -> {
                val isCenterZone = tapOffset.x in (size.width * 0.3f)..(size.width * 0.7f) &&
                    tapOffset.y in (size.height * 0.35f)..(size.height * 0.65f)
                val isLeftEdge = tapOffset.x < size.width * 0.18f
                when {
                    isCenterZone -> onToggleHud()
                    isLeftEdge -> onPreviousStep()
                    else -> onAdvanceStep()
                }
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { containerSize = it.toSize() }
            .readerGestures(
                getMode = { modeState.value },
                getCamera = { cameraState.value },
                getContainer = { containerState.value },
                getImageRect = { imageRectState.value },
                onCamera = { scale, offset ->
                    manualScale = scale
                    manualPan = offset
                },
                onEnterFree = { transform -> onPinchPauseState.value(transform) },
                onTap = { tapOffset, size -> tapHandlerState.value(tapOffset, size) }
            )
            .graphicsLayer {
                scaleX = activeScale
                scaleY = activeScale
                translationX = activeOffset.x
                translationY = activeOffset.y
            }
    ) {
        ComicPageWithBubbleContour(
            pageBitmap = pageBitmap,
            imageRect = imageRect,
            steps = state.steps,
            activeStep = state.currentStep,
            isBubbleSpotlightActive = state.currentStep is CameraStep.BubbleZoom && !isPausedByPinch,
            showDebugOverlay = state.showDebugOverlay
        )
    }
}

@Composable
fun ComicPageWithBubbleContour(
    pageBitmap: ImageBitmap,
    imageRect: Rect,
    steps: List<CameraStep>,
    activeStep: CameraStep,
    isBubbleSpotlightActive: Boolean,
    showDebugOverlay: Boolean,
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier.fillMaxSize()) {
        Image(
            bitmap = pageBitmap,
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize()
        )

        if (!imageRect.isEmpty) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                if (isBubbleSpotlightActive && activeStep is CameraStep.BubbleZoom) {
                    val bubblePath = activeStep.normalizedPolygon.toContainerPath(
                        imageRect = imageRect,
                        expandRatio = 0.04f
                    )
                    val pageAreaPath = Path().apply { addRect(imageRect) }
                    val outsideBubblePath = Path.combine(
                        operation = PathOperation.Difference,
                        path1 = pageAreaPath,
                        path2 = bubblePath
                    )

                    drawPath(
                        path = outsideBubblePath,
                        color = Color.Black.copy(alpha = 0.25f)
                    )

                    drawPath(
                        path = bubblePath,
                        color = Color.White.copy(alpha = 0.88f),
                        style = Stroke(
                            width = 2.dp.toPx(),
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        )
                    )
                }

                // Overlay de diagnóstico para visualizar viñetas y contornos detectados durante pruebas
                if (showDebugOverlay) {
                    steps.forEach { step ->
                        when (step) {
                            is CameraStep.PanelFocus -> {
                                val r = step.normalizedBounds.toContainerRect(imageRect)
                                drawRect(
                                    color = Color(0xFF00E5FF),
                                    topLeft = r.topLeft,
                                    size = r.size,
                                    style = Stroke(width = 2.dp.toPx())
                                )
                            }
                            is CameraStep.BubbleZoom -> {
                                val p = step.normalizedPolygon.toContainerPath(imageRect, expandRatio = 0.02f)
                                drawPath(
                                    path = p,
                                    color = Color(0xFFFFD54F),
                                    style = Stroke(width = 2.dp.toPx())
                                )
                            }
                            CameraStep.FullPage -> Unit
                        }
                    }
                }
            }
        }
    }
}


private const val MIN_CAMERA_SCALE = 1f
private const val MAX_CAMERA_SCALE = 4f

/**
 * Gestos del lector (reemplaza detectTransformGestures + detectTapGestures):
 *  - DOS dedos: zoom/paneo alrededor del centroide. Pausa el modo guiado/Auto-Play.
 *  - UN dedo en modo libre: paneo. En modo guiado un arrastre se ignora (no cuenta como tap).
 *  - Tap = un dedo, sin arrastre, se resuelve al soltar (sin doble-tap => sin latencia).
 *  - El arranque del zoom parte de la cámara ACTUAL (la animada), no de la objetivo: sin saltos.
 */
private fun Modifier.readerGestures(
    getMode: () -> ReaderMode,
    getCamera: () -> Pair<Float, Offset>,
    getContainer: () -> Size,
    getImageRect: () -> Rect,
    onCamera: (scale: Float, offset: Offset) -> Unit,
    onEnterFree: (ManualCameraTransform) -> Unit,
    onTap: (Offset, IntSize) -> Unit
): Modifier = pointerInput(Unit) {
    val touchSlop = viewConfiguration.touchSlop
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val startPos = down.position
        var multiTouch = false
        var dragged = false
        var enteredFree = false

        var camScale = 1f
        var camOffset = Offset.Zero
        var anchorOffset = Offset.Zero
        var cameraReady = false

        fun ensureCamera() {
            if (!cameraReady) {
                val (s, o) = getCamera()
                camScale = s
                camOffset = o
                anchorOffset = o
                cameraReady = true
            }
        }

        fun publish() {
            onCamera(camScale, camOffset)
            if (!enteredFree && getMode() !is ReaderMode.FreePinchPaused) {
                enteredFree = true
                onEnterFree(ManualCameraTransform(camScale, camOffset))
            }
        }

        do {
            val event = awaitPointerEvent()
            val pressedCount = event.changes.count { it.pressed }

            if (pressedCount >= 2) {
                multiTouch = true
                val zoom = event.calculateZoom()
                val pan = event.calculatePan()
                val centroid = event.calculateCentroid()
                if (zoom != 1f || pan != Offset.Zero) {
                    ensureCamera()
                    val container = getContainer()
                    val center = Offset(container.width / 2f, container.height / 2f)
                    val newScale = (camScale * zoom).coerceIn(MIN_CAMERA_SCALE, MAX_CAMERA_SCALE)
                    val ratio = newScale / camScale
                    val rel = centroid - center
                    // Mantiene bajo los dedos el mismo punto de la página mientras cambia la escala.
                    val raw = rel + pan - (rel - camOffset) * ratio
                    camScale = newScale
                    camOffset = if (newScale <= 1.001f) {
                        Offset.Zero
                    } else {
                        clampCameraOffset(raw, newScale, container, getImageRect(), anchorOffset)
                    }
                    publish()
                }
                event.changes.forEach { it.consume() }
            } else if (!multiTouch) {
                val change = event.changes.firstOrNull()
                if (change != null) {
                    if (!dragged && (change.position - startPos).getDistance() > touchSlop) {
                        dragged = true
                    }
                    if (dragged) {
                        if (getMode() is ReaderMode.FreePinchPaused) {
                            ensureCamera()
                            val moved = camOffset + change.positionChange()
                            camOffset = clampCameraOffset(
                                moved, camScale, getContainer(), getImageRect(), anchorOffset
                            )
                            publish()
                        }
                        change.consume()
                    }
                }
            } else {
                // Quedó un dedo tras un pellizco: se consume para que no cuente como tap.
                event.changes.forEach { it.consume() }
            }
        } while (event.changes.any { it.pressed })

        if (!multiTouch && !dragged) {
            onTap(startPos, size)
        }
    }
}

/**
 * Limita el paneo para que la página no se escape de la pantalla. El rango siempre incluye el
 * offset con el que arrancó el gesto (anchor): así el paso de cámara guiada a manual no salta.
 */
private fun clampCameraOffset(
    offset: Offset,
    scale: Float,
    container: Size,
    image: Rect,
    anchor: Offset?
): Offset {
    if (container.width <= 0f || container.height <= 0f || image.isEmpty) return offset

    fun axisRange(
        imgStart: Float,
        imgEnd: Float,
        c: Float,
        viewport: Float,
        anchorValue: Float?
    ): ClosedFloatingPointRange<Float> {
        val start = c + (imgStart - c) * scale
        val end = c + (imgEnd - c) * scale
        val a = -start
        val b = viewport - end
        val lo = if (anchorValue != null) minOf(a, b, anchorValue) else minOf(a, b)
        val hi = if (anchorValue != null) maxOf(a, b, anchorValue) else maxOf(a, b)
        return lo..hi
    }

    val rx = axisRange(image.left, image.right, container.width / 2f, container.width, anchor?.x)
    val ry = axisRange(image.top, image.bottom, container.height / 2f, container.height, anchor?.y)
    return Offset(offset.x.coerceIn(rx), offset.y.coerceIn(ry))
}
