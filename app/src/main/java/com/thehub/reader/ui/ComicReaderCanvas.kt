package com.thehub.reader.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateOffsetAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import com.thehub.reader.model.AutoPlayDurationCalculator
import com.thehub.reader.model.CameraStep
import com.thehub.reader.model.ManualCameraTransform
import com.thehub.reader.model.PageReaderUiState
import com.thehub.reader.model.RawPoint
import com.thehub.reader.model.ReaderMode
import com.thehub.reader.model.ReaderSettings
import com.thehub.reader.model.ReadingDirection
import com.thehub.reader.render.HighResPatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.min
import kotlin.math.roundToInt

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
    expandRatio: Float = 0.0f
): Path {
    val path = Path()
    if (imageRect.isEmpty || size < 3) return path

    var sumX = 0f
    var sumY = 0f
    for (pt in this) {
        sumX += pt.x
        sumY += pt.y
    }
    val cx = sumX / size
    val cy = sumY / size
    val factor = 1f + expandRatio

    val px = FloatArray(size)
    val py = FloatArray(size)
    for (i in 0 until size) {
        val pt = this[i]
        val nx = (cx + (pt.x - cx) * factor).coerceIn(0f, 1f)
        val ny = (cy + (pt.y - cy) * factor).coerceIn(0f, 1f)
        px[i] = imageRect.left + nx * imageRect.width
        py[i] = imageRect.top + ny * imageRect.height
    }

    if (size < 5) {
        path.moveTo(px[0], py[0])
        for (i in 1 until size) path.lineTo(px[i], py[i])
        path.close()
        return path
    }

    // Suavizado cuadrático cerrado por puntos medios para curvas orgánicas sin dientes de sierra al hacer zoom
    val startMidX = (px[size - 1] + px[0]) * 0.5f
    val startMidY = (py[size - 1] + py[0]) * 0.5f
    path.moveTo(startMidX, startMidY)
    for (i in 0 until size) {
        val next = (i + 1) % size
        val midX = (px[i] + px[next]) * 0.5f
        val midY = (py[i] + py[next]) * 0.5f
        path.quadraticTo(px[i], py[i], midX, midY)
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
    val safeZoom = min(desiredZoom, min(fitScaleX, fitScaleY)).coerceIn(1.1f, GUIDED_MAX_ZOOM)

    val deltaToCenter = containerCenter - targetRect.center
    val pan = Offset(
        x = deltaToCenter.x * safeZoom,
        y = deltaToCenter.y * safeZoom
    )

    return safeZoom to pan
}

private class MicroPan(val scale: Float, val startOffset: Offset, val endOffset: Offset, val durationMs: Int)

private fun computeMicroPan(
    containerSize: Size,
    imageRect: Rect,
    step: CameraStep,
    enabled: Boolean,
    rtl: Boolean
): MicroPan? {
    if (!enabled || containerSize.width <= 0f || containerSize.height <= 0f || imageRect.isEmpty) return null
    val panel = step as? CameraStep.PanelFocus ?: return null
    if (panel.hasBubbles) return null          // con diálogos se mantiene el encuadre de viñeta -> globos
    val r = panel.normalizedBounds.toContainerRect(imageRect)
    if (r.width <= 1f || r.height <= 1f) return null
    val aspect = r.width / r.height
    val horizontal = aspect > 2f && panel.normalizedBounds.width >= 0.82f
    val vertical = aspect < 0.5f && panel.normalizedBounds.height >= 0.82f
    if (!horizontal && !vertical) return null

    val cw = containerSize.width
    val ch = containerSize.height
    val z = (if (horizontal) maxOf(0.92f * cw / r.width, 0.42f * ch / r.height)
    else maxOf(0.92f * ch / r.height, 0.80f * cw / r.width)).coerceIn(1.1f, 4.5f)
    if (horizontal && r.width * z <= cw * 1.05f) return null
    if (vertical && r.height * z <= ch * 1.05f) return null

    val halfW = cw / (2f * z)
    val halfH = ch / (2f * z)
    val (p0, p1) = if (horizontal) {
        val y = r.center.y
        // LTR entra por la izquierda; RTL (manga) por la derecha
        val xa = if (rtl) r.right - halfW else r.left + halfW
        val xb = if (rtl) r.left + halfW else r.right - halfW
        Offset(xa, y) to Offset(xb, y)
    } else {
        Offset(r.center.x, r.top + halfH) to Offset(r.center.x, r.bottom - halfH)
    }
    val travel = (p1 - p0).getDistance() * z
    if (travel < 0.25f * minOf(cw, ch)) return null
    val c = Offset(cw / 2f, ch / 2f)
    fun offsetFor(p: Offset) = Offset((c.x - p.x) * z, (c.y - p.y) * z)
    return MicroPan(z, offsetFor(p0), offsetFor(p1), (1800 + travel * 1.4f).toInt().coerceIn(1800, 4200))
}

@Composable
fun ComicReaderCanvas(
    pageBitmap: ImageBitmap,
    state: PageReaderUiState,
    onAdvanceStep: () -> Unit,
    onPreviousStep: () -> Unit,
    onNextPage: () -> Unit,
    onPreviousPage: () -> Unit,
    onPeekFullPageChange: (Boolean) -> Unit,
    onToggleHud: () -> Unit,
    onDismissHint: () -> Unit,
    onPinchPause: (ManualCameraTransform) -> Unit,
    onResumeFromPinch: (advanceAfterResume: Boolean) -> Unit,
    onAutoPlayTick: (remainingMs: Long, progress: Float) -> Unit,
    onRequestHighResRegion: (Rect?, Int, Int, Long) -> Unit,
    modifier: Modifier = Modifier
) {
    val haptic = LocalHapticFeedback.current
    val gestureScope = rememberCoroutineScope()

    var containerSize by remember { mutableStateOf(Size.Zero) }
    var manualScale by remember(state.pageIndex) { mutableFloatStateOf(1f) }
    var manualPan by remember(state.pageIndex) { mutableStateOf(Offset.Zero) }

    val imageSize = remember(pageBitmap) {
        Size(pageBitmap.width.toFloat(), pageBitmap.height.toFloat())
    }
    val imageRect = remember(containerSize, imageSize) {
        computeFitImageRect(containerSize, imageSize)
    }

    val autoSpeed = (state.mode as? ReaderMode.AutoPlay)?.speed
    val latestOnTick by rememberUpdatedState(onAutoPlayTick)
    val latestOnAdvance by rememberUpdatedState(onAdvanceStep)
    val latestRequestHd by rememberUpdatedState(onRequestHighResRegion)

    LaunchedEffect(
        state.pageIndex,
        state.currentStepIndex,
        state.currentStep,
        autoSpeed,
        state.isLoadingPage,
        state.isPeekingFullPage
    ) {
        val speed = autoSpeed ?: return@LaunchedEffect
        if (state.isLoadingPage || state.isPeekingFullPage) return@LaunchedEffect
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

    val (baseGuidedScale, baseGuidedOffset) = remember(containerSize, imageRect, state.steps, state.currentStep) {
        when (val step = state.currentStep) {
            CameraStep.FullPage -> 1f to Offset.Zero
            is CameraStep.PanelFocus -> computeCenteredCameraTransform(
                containerSize = containerSize,
                imageRect = imageRect,
                normalizedTargetBounds = step.normalizedBounds,
                desiredZoom = GUIDED_MAX_ZOOM,
                fillFraction = 0.88f
            )
            is CameraStep.BubbleZoom -> {
                val parentPanelBounds = state.steps
                    .filterIsInstance<CameraStep.PanelFocus>()
                    .firstOrNull { it.panelId == step.panelId }
                    ?.normalizedBounds
                if (parentPanelBounds != null) {
                    computeCenteredCameraTransform(
                        containerSize = containerSize,
                        imageRect = imageRect,
                        normalizedTargetBounds = parentPanelBounds,
                        desiredZoom = GUIDED_MAX_ZOOM,
                        fillFraction = 0.88f
                    )
                } else {
                    1f to Offset.Zero
                }
            }
        }
    }

    // Micro-paneo: viñeta muy alargada (> 2:1) sin globos. En vez de alejar la cámara hasta achicar el
    // dibujo, se acerca y se desliza suavemente del punto de entrada de lectura al extremo opuesto.
    val microPan = remember(containerSize, imageRect, state.currentStep, state.settings.immersiveMode, state.settings.reduceMotion, state.direction) {
        computeMicroPan(
            containerSize = containerSize,
            imageRect = imageRect,
            step = state.currentStep,
            enabled = state.settings.immersiveMode && !state.settings.reduceMotion,
            rtl = state.direction == ReadingDirection.RTL
        )
    }
    // El deslizamiento es un cambio de OBJETIVO de la cámara (inicio -> fin) y no un desplazamiento
    // aparte: así, al pasar al paso siguiente, la cámara sale desde donde está sin saltos.
    var microStartedFor by remember { mutableStateOf<MicroPan?>(null) }
    LaunchedEffect(microPan, state.pageIndex) {
        microStartedFor = null
        val mp = microPan ?: return@LaunchedEffect
        delay(520) // deja que la cámara llegue al encuadre de entrada
        microStartedFor = mp
    }
    val microActive = microPan != null && microStartedFor === microPan
    val guidedScale = microPan?.scale ?: baseGuidedScale
    val guidedOffset = if (microPan == null) {
        baseGuidedOffset
    } else if (microActive) {
        microPan.endOffset
    } else {
        microPan.startOffset
    }

    val rawTargetScale = if (isPausedByPinch) manualScale else guidedScale
    val rawTargetOffset = if (isPausedByPinch) manualPan else guidedOffset

    // Mientras pellizcamos usa snap() para mantener animatedScale sincronizado; al soltar
    // con un tap vuelve a spring() para una transición elástica sin saltos bruscos.
    val scaleSpec: AnimationSpec<Float> =
        if (state.reduceMotion || isPausedByPinch) {
            snap()
        } else {
            spring(dampingRatio = 0.86f, stiffness = Spring.StiffnessMediumLow)
        }
    val offsetSpec: AnimationSpec<Offset> =
        if (state.reduceMotion || isPausedByPinch) {
            snap()
        } else if (microActive && microPan != null) {
            tween(durationMillis = microPan.durationMs, easing = FastOutSlowInEasing)
        } else {
            spring(dampingRatio = 0.86f, stiffness = Spring.StiffnessMediumLow)
        }

    val animatedScaleState = animateFloatAsState(
        targetValue = rawTargetScale,
        animationSpec = scaleSpec,
        label = "cameraScale"
    )
    val animatedOffsetState = animateOffsetAsState(
        targetValue = rawTargetOffset,
        animationSpec = offsetSpec,
        label = "cameraOffset"
    )

    val viewport = remember(containerSize, guidedScale, guidedOffset) {
        val cx = containerSize.width / 2f
        val cy = containerSize.height / 2f
        val z = guidedScale.coerceAtLeast(0.01f)
        Rect(
            left = cx + (0f - cx - guidedOffset.x) / z,
            top = cy + (0f - cy - guidedOffset.y) / z,
            right = cx + (containerSize.width - cx - guidedOffset.x) / z,
            bottom = cy + (containerSize.height - cy - guidedOffset.y) / z
        )
    }

    // Dispara el renderizado HD bajo demanda (BitmapRegionDecoder / PdfRenderer)
    LaunchedEffect(
        state.pageIndex,
        state.currentStep,
        isPausedByPinch,
        manualScale,
        manualPan,
        containerSize,
        imageRect
    ) {
        if (containerSize.width <= 0f || containerSize.height <= 0f || imageRect.isEmpty) {
            return@LaunchedEffect
        }
        val screenW = containerSize.width.roundToInt()
        val screenH = containerSize.height.roundToInt()

        if (isPausedByPinch) {
            if (manualScale <= 1.15f) {
                latestRequestHd(null, screenW, screenH, 0L)
            } else {
                val cx = containerSize.width / 2f
                val cy = containerSize.height / 2f
                val visLeft = cx + (0f - cx - manualPan.x) / manualScale
                val visTop = cy + (0f - cy - manualPan.y) / manualScale
                val visRight = cx + (containerSize.width - cx - manualPan.x) / manualScale
                val visBottom = cy + (containerSize.height - cy - manualPan.y) / manualScale

                val normLeft = ((visLeft - imageRect.left) / imageRect.width).coerceIn(0f, 1f)
                val normTop = ((visTop - imageRect.top) / imageRect.height).coerceIn(0f, 1f)
                val normRight = ((visRight - imageRect.left) / imageRect.width).coerceIn(0f, 1f)
                val normBottom = ((visBottom - imageRect.top) / imageRect.height).coerceIn(0f, 1f)

                if (normRight - normLeft > 0.02f && normBottom - normTop > 0.02f) {
                    latestRequestHd(
                        Rect(normLeft, normTop, normRight, normBottom),
                        (screenW * 1.6f).roundToInt(),
                        (screenH * 1.6f).roundToInt(),
                        45L
                    )
                }
            }
        } else {
            when (val step = state.currentStep) {
                CameraStep.FullPage -> latestRequestHd(null, screenW, screenH, 0L)
                is CameraStep.PanelFocus -> {
                    // Tamaño real en pantalla = tamaño de la viñeta * zoom de la cámara (el micro-paneo
                    // llega a 4,5x): se pide esa resolución para que no se vea blanda.
                    val shown = step.normalizedBounds.toContainerRect(imageRect)
                    val wantW = (shown.width * guidedScale).roundToInt().coerceAtLeast(screenW)
                    val wantH = (shown.height * guidedScale).roundToInt().coerceAtLeast(screenH)
                    latestRequestHd(step.normalizedBounds, wantW, wantH, 0L)
                }
                is CameraStep.BubbleZoom -> {
                    val parentPanelBounds = state.steps
                        .filterIsInstance<CameraStep.PanelFocus>()
                        .firstOrNull { it.panelId == step.panelId }
                        ?.normalizedBounds
                    val targetRect = if (parentPanelBounds != null) {
                        Rect(
                            left = minOf(parentPanelBounds.left, step.normalizedBounds.left),
                            top = minOf(parentPanelBounds.top, step.normalizedBounds.top),
                            right = maxOf(parentPanelBounds.right, step.normalizedBounds.right),
                            bottom = maxOf(parentPanelBounds.bottom, step.normalizedBounds.bottom)
                        )
                    } else {
                        step.normalizedBounds
                    }
                    latestRequestHd(targetRect, (screenW * 2.2f).roundToInt(), (screenH * 2.2f).roundToInt(), 0L)
                }
            }
        }
    }

    val modeState = rememberUpdatedState(state.mode)
    val directionState = rememberUpdatedState(state.direction)
    val isAtEndState = rememberUpdatedState(
        state.pageIndex + 1 >= state.totalPages && state.currentStepIndex + 1 >= state.steps.size
    )
    val cameraState = rememberUpdatedState(
        if (isPausedByPinch) (manualScale to manualPan) else (animatedScaleState.value to animatedOffsetState.value)
    )
    val containerState = rememberUpdatedState(containerSize)
    val imageRectState = rememberUpdatedState(imageRect)
    val onPinchPauseState = rememberUpdatedState(onPinchPause)

    val tapHandlerState = rememberUpdatedState<(Offset, IntSize) -> Unit> { tapOffset, size ->
        if (state.showGestureHint) onDismissHint()
        val isCenterZone = tapOffset.x in (size.width * 0.26f)..(size.width * 0.74f) &&
            tapOffset.y in (size.height * 0.25f)..(size.height * 0.75f)
        when (modeState.value) {
            is ReaderMode.FreePinchPaused -> {
                // En zoom manual, tocar el centro abre/cierra el HUD sin perder el zoom;
                // para salir del zoom manual se usa doble tap, pellizco hacia afuera o la pill superior.
                if (isCenterZone) onToggleHud()
            }
            else -> {
                val isLeftThird = tapOffset.x < size.width * 0.26f
                val isRightThird = tapOffset.x > size.width * 0.74f

                when {
                    isCenterZone -> onToggleHud()
                    directionState.value == ReadingDirection.RTL -> {
                        if (isRightThird) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onPreviousStep()
                        } else {
                            haptic.performHapticFeedback(
                                if (isAtEndState.value) HapticFeedbackType.LongPress
                                else HapticFeedbackType.TextHandleMove
                            )
                            onAdvanceStep()
                        }
                    }
                    else -> {
                        if (isLeftThird) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onPreviousStep()
                        } else {
                            haptic.performHapticFeedback(
                                if (isAtEndState.value) HapticFeedbackType.LongPress
                                else HapticFeedbackType.TextHandleMove
                            )
                            onAdvanceStep()
                        }
                    }
                }
            }
        }
    }

    val doubleTapHandlerState = rememberUpdatedState<(Offset, IntSize) -> Unit> { tapOffset, _ ->
        if (state.showGestureHint) onDismissHint()
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        if (modeState.value is ReaderMode.FreePinchPaused) {
            manualScale = 1f
            manualPan = Offset.Zero
            onResumeFromPinch(false)
        } else {
            val container = containerState.value
            val imgRect = imageRectState.value
            val (curScale, curOffset) = cameraState.value
            val targetZoom = maxOf(2.5f, (curScale * 1.45f).coerceAtMost(MAX_CAMERA_SCALE))
            val center = Offset(container.width / 2f, container.height / 2f)
            val unscaledPoint = center + (tapOffset - center - curOffset) / curScale.coerceAtLeast(0.1f)
            val rawPan = Offset(
                x = (center.x - unscaledPoint.x) * targetZoom,
                y = (center.y - unscaledPoint.y) * targetZoom
            )
            val clampedPan = clampCameraOffset(rawPan, targetZoom, container, imgRect)
            manualScale = targetZoom
            manualPan = clampedPan
            onPinchPauseState.value(ManualCameraTransform(targetZoom, clampedPan))
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { containerSize = it.toSize() }
            .readerGestures(
                scope = gestureScope,
                getMode = { modeState.value },
                getDirection = { directionState.value },
                getCamera = { cameraState.value },
                getContainer = { containerState.value },
                getImageRect = { imageRectState.value },
                onCamera = { scale, offset ->
                    manualScale = scale
                    manualPan = offset
                },
                onEnterFree = { transform ->
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onPinchPauseState.value(transform)
                },
                onTap = { tapOffset, size -> tapHandlerState.value(tapOffset, size) },
                onDoubleTap = { tapOffset, size -> doubleTapHandlerState.value(tapOffset, size) },
                onSwipeNextPage = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onNextPage()
                },
                onSwipePreviousPage = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onPreviousPage()
                },
                onPeekFullPageChange = { peeking ->
                    if (peeking) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onPeekFullPageChange(peeking)
                },
                onToggleHudGesture = onToggleHud,
                onExitPinchGesture = {
                    manualScale = 1f
                    manualPan = Offset.Zero
                    onResumeFromPinch(false)
                }
            )
            .graphicsLayer {
                val activeScale = if (isPausedByPinch) manualScale else animatedScaleState.value
                val activeOffset = if (isPausedByPinch) manualPan else animatedOffsetState.value
                scaleX = activeScale
                scaleY = activeScale
                translationX = activeOffset.x
                translationY = activeOffset.y
            }
    ) {
        ComicPageWithBubbleContour(
            pageBitmap = pageBitmap,
            highResPatch = state.highResPatch?.takeIf { it.pageIndex == state.pageIndex },
            imageRect = imageRect,
            steps = state.steps,
            activeStep = state.currentStep,
            isFocusActive = !isPausedByPinch,
            viewport = viewport,
            settings = state.settings,
            showDebugOverlay = state.showDebugOverlay
        )
    }
}

/**
 * Superpone un parche decodificado a resolución nativa 1:1 con alineación sub-píxel
 * mediante `graphicsLayer` y un crossfade suave de 120 ms para evitar saltos visuales.
 */
@Composable
private fun HighResPatchLayer(
    patch: HighResPatch?,
    imageRect: Rect,
    reduceMotion: Boolean
) {
    if (patch == null || imageRect.isEmpty) return
    val density = LocalDensity.current
    val dstRect = patch.normalizedRect.toContainerRect(imageRect)
    if (dstRect.width <= 1f || dstRect.height <= 1f) return

    var visible by remember(patch) { mutableStateOf(reduceMotion) }
    LaunchedEffect(patch, reduceMotion) {
        visible = true
    }
    val patchAlphaState = animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = tween(durationMillis = if (reduceMotion) 0 else 120),
        label = "hdPatchFade"
    )

    val widthDp = with(density) { dstRect.width.toDp() }
    val heightDp = with(density) { dstRect.height.toDp() }

    Image(
        bitmap = patch.bitmap,
        contentDescription = null,
        contentScale = ContentScale.FillBounds,
        filterQuality = FilterQuality.High,
        modifier = Modifier
            .size(widthDp, heightDp)
            .graphicsLayer {
                translationX = dstRect.left
                translationY = dstRect.top
                alpha = patchAlphaState.value
            }
    )
}

@Composable
fun ComicPageWithBubbleContour(
    pageBitmap: ImageBitmap,
    highResPatch: HighResPatch?,
    imageRect: Rect,
    steps: List<CameraStep>,
    activeStep: CameraStep,
    isFocusActive: Boolean,
    viewport: Rect,
    settings: ReaderSettings,
    showDebugOverlay: Boolean,
    modifier: Modifier = Modifier
) {
    val reduceMotion = settings.reduceMotion
    val focusAmountState: State<Float> = animateFloatAsState(
        targetValue = if (isFocusActive && activeStep !is CameraStep.FullPage) 1f else 0f,
        animationSpec = tween(durationMillis = if (reduceMotion) 0 else 280),
        label = "focusAmount"
    )

    val activePanelId: Int? = when (activeStep) {
        is CameraStep.PanelFocus -> activeStep.panelId
        is CameraStep.BubbleZoom -> activeStep.panelId
        CameraStep.FullPage -> null
    }
    val panelBounds: Rect? = remember(steps, activePanelId) {
        activePanelId?.let { id ->
            steps.filterIsInstance<CameraStep.PanelFocus>().firstOrNull { it.panelId == id }?.normalizedBounds
        }
    }

    val panelPop = remember { Animatable(1f) }
    val bubblePop = remember { Animatable(0f) }
    val bubbleKey = (activeStep as? CameraStep.BubbleZoom)?.bubbleId

    LaunchedEffect(pageBitmap, activePanelId, reduceMotion) {
        if (reduceMotion || activePanelId == null) {
            panelPop.snapTo(1f)
        } else {
            panelPop.snapTo(0.96f)
            panelPop.animateTo(1f, spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow))
        }
    }
    LaunchedEffect(pageBitmap, bubbleKey, reduceMotion) {
        if (bubbleKey == null) {
            bubblePop.snapTo(0f)
        } else if (reduceMotion) {
            bubblePop.snapTo(1f)
        } else {
            bubblePop.snapTo(0f)
            bubblePop.animateTo(1f, spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMediumLow))
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        // 1) Página nítida (+ parche HD cuando no hay foco)
        Box(modifier = Modifier.fillMaxSize()) {
            Image(
                bitmap = pageBitmap,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                filterQuality = FilterQuality.High,
                modifier = Modifier.fillMaxSize()
            )
            if (!isFocusActive) {
                HighResPatchLayer(
                    patch = highResPatch,
                    imageRect = imageRect,
                    reduceMotion = reduceMotion
                )
            }
        }

        // 2) Copia desenfocada por GPU. El RenderEffect se crea UNA sola vez (por radio) y solo se
        //    anima el alpha: el blur queda cacheado en la capa y no se recalcula en cada frame.
        val blurPx = with(LocalDensity.current) { settings.blurRadiusDp.dp.toPx() }
        val blurEffect = remember(blurPx) {
            if (blurPx > 0.5f) BlurEffect(blurPx, blurPx, TileMode.Clamp) else null
        }
        Image(
            bitmap = pageBitmap,
            contentDescription = null,
            contentScale = ContentScale.Fit,
            filterQuality = FilterQuality.High,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val a = focusAmountState.value
                    alpha = a
                    renderEffect = if (a > 0.01f) blurEffect else null
                }
        )

        if (!imageRect.isEmpty) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val fa = focusAmountState.value
                if (fa > 0f) {
                    drawRect(
                        color = Color.Black.copy(alpha = settings.dimIntensity * fa),
                        topLeft = imageRect.topLeft,
                        size = imageRect.size
                    )
                }
            }

            // 2) Viñeta enfocada a resolución nativa 1:1
            if (panelBounds != null) {
                val panelRect = panelBounds.toContainerRect(imageRect)
                PopupRegion(
                    pageBitmap = pageBitmap,
                    highResPatch = highResPatch,
                    imageRect = imageRect,
                    targetScale = 1f,
                    animProgress = { panelPop.value },
                    amount = { focusAmountState.value },
                    origin = panelRect.center,
                    dimInside = if (activeStep is CameraStep.BubbleZoom) (settings.dimIntensity * 0.62f) else 0f,
                    reduceMotion = reduceMotion,
                    buildPath = {
                        Path().apply {
                            addRoundRect(RoundRect(panelRect, CornerRadius(4.dp.toPx())))
                        }
                    }
                )
            }

            // 3) Globo agrandado con recorte orgánico v4.9 intacto y nitidez 1:1
            if (activeStep is CameraStep.BubbleZoom) {
                val bubbleRect = activeStep.normalizedBounds.toContainerRect(imageRect)
                val margin = 0.05f * min(viewport.width, viewport.height)
                val inset = Rect(
                    viewport.left + margin, viewport.top + margin,
                    viewport.right - margin, viewport.bottom - margin
                )
                val bw = bubbleRect.width.coerceAtLeast(1f)
                val bh = bubbleRect.height.coerceAtLeast(1f)
                val bubbleTargetScale =
                    min(settings.bubbleMaxZoom, min(inset.width * 0.86f / bw, inset.height * 0.86f / bh)).coerceAtLeast(1f)
                val halfW = bw * bubbleTargetScale / 2f
                val halfH = bh * bubbleTargetScale / 2f
                val targetCx = if (inset.width >= 2f * halfW) {
                    bubbleRect.center.x.coerceIn(inset.left + halfW, inset.right - halfW)
                } else inset.center.x
                val targetCy = if (inset.height >= 2f * halfH) {
                    bubbleRect.center.y.coerceIn(inset.top + halfH, inset.bottom - halfH)
                } else inset.center.y
                val bubbleShift = Offset(targetCx - bubbleRect.center.x, targetCy - bubbleRect.center.y)

                PopupRegion(
                    pageBitmap = pageBitmap,
                    highResPatch = highResPatch,
                    imageRect = imageRect,
                    targetScale = bubbleTargetScale,
                    translation = bubbleShift,
                    animProgress = { bubblePop.value },
                    amount = { focusAmountState.value },
                    origin = bubbleRect.center,
                    dimInside = 0f,
                    reduceMotion = reduceMotion,
                    buildPath = {
                        activeStep.normalizedPolygon.toContainerPath(
                            imageRect = imageRect,
                            expandRatio = 0.0f
                        )
                    }
                )
            }

            if (showDebugOverlay) {
                Canvas(modifier = Modifier.fillMaxSize()) {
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
                                val p = step.normalizedPolygon.toContainerPath(imageRect, expandRatio = 0.0f)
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

@Composable
private fun PopupRegion(
    pageBitmap: ImageBitmap,
    highResPatch: HighResPatch?,
    imageRect: Rect,
    targetScale: Float,
    animProgress: () -> Float,
    amount: () -> Float,
    origin: Offset,
    dimInside: Float,
    reduceMotion: Boolean,
    buildPath: DrawScope.() -> Path,
    translation: Offset = Offset.Zero
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                val p = animProgress()
                val a = amount().coerceIn(0f, 1f)
                val currentScale = 1f + (targetScale - 1f) * p
                scaleX = currentScale
                scaleY = currentScale
                translationX = translation.x * p
                translationY = translation.y * p
                alpha = a
                transformOrigin = TransformOrigin(
                    pivotFractionX = if (size.width > 0f) origin.x / size.width else 0.5f,
                    pivotFractionY = if (size.height > 0f) origin.y / size.height else 0.5f
                )
            }
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawWithContent {
                    if (amount() <= 0.01f) return@drawWithContent
                    val path = buildPath()
                    clipPath(path) { this@drawWithContent.drawContent() }
                }
        ) {
            Image(
                bitmap = pageBitmap,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                filterQuality = FilterQuality.High,
                modifier = Modifier.fillMaxSize()
            )
            HighResPatchLayer(
                patch = highResPatch,
                imageRect = imageRect,
                reduceMotion = reduceMotion
            )
        }
        if (dimInside > 0f) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                if (amount() <= 0.01f) return@Canvas
                val path = buildPath()
                drawPath(path = path, color = Color.Black.copy(alpha = dimInside))
            }
        }
    }
}

/** Tope del zoom guiado: la viñeta llena el 88% de la pantalla (antes 2.0x dejaba viñetas angostas diminutas). */
private const val GUIDED_MAX_ZOOM = 5f
private const val MIN_CAMERA_SCALE = 1f
private const val MAX_CAMERA_SCALE = 6f
private const val DOUBLE_TAP_WINDOW_MS = 185L
private const val PEEK_HOLD_DELAY_MS = 360L

private fun Modifier.readerGestures(
    scope: CoroutineScope,
    getMode: () -> ReaderMode,
    getDirection: () -> ReadingDirection,
    getCamera: () -> Pair<Float, Offset>,
    getContainer: () -> Size,
    getImageRect: () -> Rect,
    onCamera: (scale: Float, offset: Offset) -> Unit,
    onEnterFree: (ManualCameraTransform) -> Unit,
    onTap: (Offset, IntSize) -> Unit,
    onDoubleTap: (Offset, IntSize) -> Unit,
    onSwipeNextPage: () -> Unit,
    onSwipePreviousPage: () -> Unit,
    onPeekFullPageChange: (Boolean) -> Unit,
    onToggleHudGesture: () -> Unit,
    onExitPinchGesture: () -> Unit
): Modifier = pointerInput(Unit) {
    val touchSlop = viewConfiguration.touchSlop
    val swipeMinPx = maxOf(touchSlop * 3f, 72.dp.toPx())
    var pendingTapJob: Job? = null
    var lastTapPos = Offset.Zero

    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val startPos = down.position
        var lastPos = startPos
        var multiTouch = false
        var dragged = false
        var enteredFree = false
        var peekingByHold = false

        val longPressJob = if (getMode() !is ReaderMode.FreePinchPaused) {
            scope.launch {
                delay(PEEK_HOLD_DELAY_MS)
                peekingByHold = true
                onPeekFullPageChange(true)
            }
        } else {
            null
        }

        var camScale = 1f
        var camOffset = Offset.Zero
        var cameraReady = false

        fun ensureCamera() {
            if (!cameraReady) {
                val (s, o) = getCamera()
                camScale = s
                camOffset = o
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

        try {
            do {
                val event = awaitPointerEvent()
                val pressedCount = event.changes.count { it.pressed }

                if (pressedCount >= 2) {
                    multiTouch = true
                    pendingTapJob?.cancel()
                    longPressJob?.cancel()
                    if (peekingByHold) {
                        peekingByHold = false
                        onPeekFullPageChange(false)
                    }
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
                        val raw = rel + pan - (rel - camOffset) * ratio
                        camScale = newScale
                        camOffset = if (newScale <= 1.001f) {
                            Offset.Zero
                        } else {
                            clampCameraOffset(raw, newScale, container, getImageRect())
                        }
                        publish()
                    }
                    event.changes.forEach { it.consume() }
                } else if (!multiTouch) {
                    val change = event.changes.firstOrNull()
                    if (change != null) {
                        lastPos = change.position
                        if (!dragged && (change.position - startPos).getDistance() > touchSlop) {
                            dragged = true
                            pendingTapJob?.cancel()
                            longPressJob?.cancel()
                        }
                        if (dragged) {
                            if (getMode() is ReaderMode.FreePinchPaused) {
                                ensureCamera()
                                val moved = camOffset + change.positionChange()
                                camOffset = clampCameraOffset(
                                    moved, camScale, getContainer(), getImageRect()
                                )
                                publish()
                            }
                            change.consume()
                        }
                    }
                } else {
                    event.changes.forEach { it.consume() }
                }
            } while (event.changes.any { it.pressed })
        } finally {
            longPressJob?.cancel()
            if (peekingByHold) {
                onPeekFullPageChange(false)
            }
        }

        if (multiTouch && getMode() is ReaderMode.FreePinchPaused && camScale <= 1.04f) {
            onExitPinchGesture()
            return@awaitEachGesture
        }

        if (!multiTouch && !peekingByHold) {
            if (!dragged) {
                val activeTap = pendingTapJob
                if (activeTap != null && activeTap.isActive && (startPos - lastTapPos).getDistance() <= touchSlop * 4.5f) {
                    activeTap.cancel()
                    pendingTapJob = null
                    onDoubleTap(startPos, size)
                } else {
                    activeTap?.cancel()
                    lastTapPos = startPos
                    pendingTapJob = scope.launch {
                        delay(DOUBLE_TAP_WINDOW_MS)
                        onTap(startPos, size)
                    }
                }
            } else if (getMode() !is ReaderMode.FreePinchPaused) {
                val dx = lastPos.x - startPos.x
                val dy = lastPos.y - startPos.y
                if (kotlin.math.abs(dx) >= swipeMinPx && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.35f) {
                    val isRtl = getDirection() == ReadingDirection.RTL
                    if (dx < 0f) {
                        if (isRtl) onSwipePreviousPage() else onSwipeNextPage()
                    } else {
                        if (isRtl) onSwipeNextPage() else onSwipePreviousPage()
                    }
                } else if (kotlin.math.abs(dy) >= swipeMinPx && kotlin.math.abs(dy) > kotlin.math.abs(dx) * 1.35f) {
                    // Deslizar arriba o abajo abre/oculta el menú sin riesgo de avanzar el cómic por error
                    onToggleHudGesture()
                }
            }
        }
    }
}

private fun clampCameraOffset(
    offset: Offset,
    scale: Float,
    container: Size,
    image: Rect
): Offset {
    if (container.width <= 0f || container.height <= 0f || image.isEmpty) return offset

    fun axisRange(
        imgStart: Float,
        imgEnd: Float,
        c: Float,
        viewport: Float
    ): ClosedFloatingPointRange<Float> {
        val start = c + (imgStart - c) * scale
        val end = c + (imgEnd - c) * scale
        val scaledLen = end - start
        return if (scaledLen <= viewport) {
            // Si el eje aún cabe en pantalla, lo centramos suave sin permitir arrastrar fuera de la vista
            val centered = (viewport - scaledLen) * 0.5f - (imgStart - c) * scale - c
            centered..centered
        } else {
            val minOff = viewport - end
            val maxOff = -start
            minOf(minOff, maxOff)..maxOf(minOff, maxOff)
        }
    }

    val rx = axisRange(image.left, image.right, container.width / 2f, container.width)
    val ry = axisRange(image.top, image.bottom, container.height / 2f, container.height)
    return Offset(offset.x.coerceIn(rx), offset.y.coerceIn(ry))
}
