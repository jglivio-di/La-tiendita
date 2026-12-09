package com.thehub.reader.ui

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateOffsetAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import com.thehub.reader.model.PageReaderUiState
import com.thehub.reader.model.ReaderMode
import com.thehub.reader.ui.theme.LaTienditaColors
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

/**
 * Modo de lectura opcional en scroll vertical continuo estilo Webtoon:
 *  - Tira vertical continua a ancho completo (`ContentScale.FillWidth`) con separación configurable.
 *  - Sincronización bidireccional con el scrubber y progreso guardado (`onVisiblePageChanged`).
 *  - Pinch-to-zoom (`1.0x`–`3.0x`), paneo horizontal cuando está ampliado, doble tap para zoom 2x y tap simple para mostrar/ocultar HUD.
 *  - Auto-scroll fluido continuo cuando se activa el botón Auto-Play.
 */
@Composable
fun WebtoonReaderView(
    state: PageReaderUiState,
    onToggleHud: () -> Unit,
    onDismissHint: () -> Unit,
    onStopAutoPlay: () -> Unit,
    onVisiblePageChanged: (Int) -> Unit,
    onLoadPageBitmap: suspend (Int) -> ImageBitmap?,
    onPrefetchWindow: (Int) -> Unit,
    getCachedPageAspectRatio: (Int) -> Float,
    modifier: Modifier = Modifier
) {
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val gestureScope = rememberCoroutineScope()

    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = state.pageIndex.coerceIn(0, (state.totalPages - 1).coerceAtLeast(0))
    )

    var containerSize by remember { mutableStateOf(Size.Zero) }
    var targetScale by remember(state.comicTitle) { mutableFloatStateOf(1f) }
    var targetPan by remember(state.comicTitle) { mutableStateOf(Offset.Zero) }
    var isPinching by remember { mutableStateOf(false) }

    val scaleSpec: AnimationSpec<Float> = if (state.reduceMotion || isPinching) {
        snap()
    } else {
        spring(dampingRatio = 0.86f, stiffness = Spring.StiffnessMediumLow)
    }
    val panSpec: AnimationSpec<Offset> = if (state.reduceMotion || isPinching) {
        snap()
    } else {
        spring(dampingRatio = 0.86f, stiffness = Spring.StiffnessMediumLow)
    }

    val animatedScale by animateFloatAsState(
        targetValue = targetScale,
        animationSpec = scaleSpec,
        label = "webtoonScale"
    )
    val animatedPan by animateOffsetAsState(
        targetValue = targetPan,
        animationSpec = panSpec,
        label = "webtoonPan"
    )

    // Rastrea la página que ocupa el centro vertical del viewport mientras el usuario scrollea
    var lastScrolledPage by remember(state.comicTitle) { mutableIntStateOf(state.pageIndex) }
    val latestOnVisiblePageChanged by rememberUpdatedState(onVisiblePageChanged)
    val latestOnPrefetchWindow by rememberUpdatedState(onPrefetchWindow)

    LaunchedEffect(listState, state.totalPages) {
        snapshotFlow {
            val layoutInfo = listState.layoutInfo
            val visibleItems = layoutInfo.visibleItemsInfo
            if (visibleItems.isEmpty()) {
                listState.firstVisibleItemIndex
            } else {
                val viewportCenter = (layoutInfo.viewportStartOffset + layoutInfo.viewportEndOffset) / 2
                visibleItems.minByOrNull { item ->
                    val itemCenter = item.offset + item.size / 2
                    abs(itemCenter - viewportCenter)
                }?.index ?: listState.firstVisibleItemIndex
            }
        }
            .distinctUntilChanged()
            .collect { dominantIdx ->
                val clamped = dominantIdx.coerceIn(0, (state.totalPages - 1).coerceAtLeast(0))
                lastScrolledPage = clamped
                latestOnVisiblePageChanged(clamped)
                latestOnPrefetchWindow(clamped)
            }
    }

    // Si el usuario salta de página desde el scrubber inferior o botones, sincroniza el scroll
    LaunchedEffect(state.pageIndex, state.reduceMotion) {
        val target = state.pageIndex.coerceIn(0, (state.totalPages - 1).coerceAtLeast(0))
        if (target != lastScrolledPage && !listState.isScrollInProgress) {
            lastScrolledPage = target
            if (targetScale > 1.05f) {
                targetScale = 1f
                targetPan = Offset.Zero
            }
            val distance = abs(listState.firstVisibleItemIndex - target)
            if (state.reduceMotion || distance > 3) {
                listState.scrollToItem(target)
            } else {
                listState.animateScrollToItem(target)
            }
            latestOnPrefetchWindow(target)
        }
    }

    // Auto-scroll continuo cuando AutoPlay está activo en modo Webtoon
    val autoSpeed = (state.mode as? ReaderMode.AutoPlay)?.speed
    val latestOnStopAutoPlay by rememberUpdatedState(onStopAutoPlay)
    LaunchedEffect(autoSpeed, listState) {
        val speed = autoSpeed ?: return@LaunchedEffect
        val basePxPerSec = with(density) { 185.dp.toPx() }
        val pxPerSec = basePxPerSec * speed.multiplier
        var lastFrameNanos = withFrameNanos { it }

        while (isActive) {
            val now = withFrameNanos { it }
            val dtSec = ((now - lastFrameNanos).coerceIn(0L, 100_000_000L)) / 1_000_000_000f
            lastFrameNanos = now

            if (!listState.canScrollForward) {
                latestOnStopAutoPlay()
                break
            }
            listState.scrollBy(pxPerSec * dtSec)
        }
    }

    val containerState = rememberUpdatedState(containerSize)
    val scaleState = rememberUpdatedState(targetScale)
    val panState = rememberUpdatedState(targetPan)
    val hintState = rememberUpdatedState(state.showGestureHint)
    val modeState = rememberUpdatedState(state.mode)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(LaTienditaColors.CanvasBackground)
            .onSizeChanged { containerSize = it.toSize() }
            .webtoonZoomAndTapGestures(
                scope = gestureScope,
                getContainer = { containerState.value },
                getScale = { scaleState.value },
                getPan = { panState.value },
                onPinchStateChanged = { pinching -> isPinching = pinching },
                onTransformChanged = { newScale, newPan ->
                    targetScale = newScale
                    targetPan = newPan
                },
                onUserManualScroll = {
                    if (modeState.value is ReaderMode.AutoPlay) {
                        latestOnStopAutoPlay()
                    }
                },
                onTap = {
                    if (hintState.value) onDismissHint()
                    onToggleHud()
                },
                onDoubleTap = { tapOffset ->
                    if (hintState.value) onDismissHint()
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    if (scaleState.value > 1.05f) {
                        targetScale = 1f
                        targetPan = Offset.Zero
                    } else {
                        val c = containerState.value
                        val zoom = 2.0f
                        val center = Offset(c.width / 2f, c.height / 2f)
                        val rel = tapOffset - center
                        val rawPan = Offset(
                            x = -rel.x * (zoom - 1f),
                            y = -rel.y * (zoom - 1f)
                        )
                        targetScale = zoom
                        targetPan = clampWebtoonPan(rawPan, zoom, c)
                    }
                }
            )
    ) {
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(vertical = 0.dp),
            verticalArrangement = Arrangement.spacedBy(state.settings.webtoonPageGapDp.dp),
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = animatedScale
                    scaleY = animatedScale
                    translationX = animatedPan.x
                    translationY = animatedPan.y
                }
        ) {
            items(
                count = state.totalPages.coerceAtLeast(1),
                key = { index -> "${state.comicTitle}_$index" }
            ) { pageIndex ->
                WebtoonPageStripItem(
                    pageIndex = pageIndex,
                    totalPages = state.totalPages,
                    comicKey = state.comicTitle,
                    initialAspectRatio = getCachedPageAspectRatio(pageIndex),
                    onLoadPageBitmap = onLoadPageBitmap
                )
            }
        }

        // Indicador flotante cuando el usuario hace zoom libre en Webtoon
        if (targetScale > 1.05f) {
            Surface(
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    targetScale = 1f
                    targetPan = Offset.Zero
                },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .systemBarsPadding()
                    .padding(top = 12.dp),
                shape = RoundedCornerShape(50),
                color = LaTienditaColors.HudGlass,
                border = BorderStroke(1.dp, LaTienditaColors.BorderSubtle)
            ) {
                Text(
                    text = "Zoom ${String.format(Locale.US, "%.1fx", targetScale)} • Doble tap o tocá para restablecer",
                    color = LaTienditaColors.TextPrimary,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                )
            }
        }
    }
}

@Composable
private fun WebtoonPageStripItem(
    pageIndex: Int,
    totalPages: Int,
    comicKey: String,
    initialAspectRatio: Float,
    onLoadPageBitmap: suspend (Int) -> ImageBitmap?
) {
    val pageBitmap by produceState<ImageBitmap?>(
        initialValue = null,
        key1 = comicKey,
        key2 = pageIndex
    ) {
        value = onLoadPageBitmap(pageIndex)
    }

    val bmp = pageBitmap
    if (bmp != null) {
        Image(
            bitmap = bmp,
            contentDescription = "Página ${pageIndex + 1} de $totalPages",
            contentScale = ContentScale.FillWidth,
            filterQuality = FilterQuality.High,
            modifier = Modifier.fillMaxWidth()
        )
    } else {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(initialAspectRatio.coerceIn(0.35f, 2.2f))
                .background(LaTienditaColors.SurfaceBase),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(24.dp),
                    strokeWidth = 2.dp,
                    color = LaTienditaColors.AccentGold.copy(alpha = 0.75f)
                )
                Text(
                    text = "Pág. ${pageIndex + 1}",
                    style = MaterialTheme.typography.labelSmall,
                    color = LaTienditaColors.TextSecondary
                )
            }
        }
    }
}

private const val WEBTOON_MIN_SCALE = 1f
private const val WEBTOON_MAX_SCALE = 3f
private const val WEBTOON_DOUBLE_TAP_MS = 185L

private fun Modifier.webtoonZoomAndTapGestures(
    scope: kotlinx.coroutines.CoroutineScope,
    getContainer: () -> Size,
    getScale: () -> Float,
    getPan: () -> Offset,
    onPinchStateChanged: (Boolean) -> Unit,
    onTransformChanged: (Float, Offset) -> Unit,
    onUserManualScroll: () -> Unit,
    onTap: () -> Unit,
    onDoubleTap: (Offset) -> Unit
): Modifier = pointerInput(Unit) {
    val touchSlop = viewConfiguration.touchSlop
    var pendingTapJob: Job? = null
    var lastTapPos = Offset.Zero

    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val startPos = down.position
        var multiTouch = false
        var dragged = false

        var curScale = getScale()
        var curPan = getPan()

        try {
            do {
                val event = awaitPointerEvent()
                val pressedCount = event.changes.count { it.pressed }

                if (pressedCount >= 2) {
                    if (!multiTouch) {
                        multiTouch = true
                        onPinchStateChanged(true)
                        curScale = getScale()
                        curPan = getPan()
                    }
                    pendingTapJob?.cancel()

                    val zoom = event.calculateZoom()
                    val pan = event.calculatePan()
                    val centroid = event.calculateCentroid()
                    if (zoom != 1f || pan != Offset.Zero) {
                        val container = getContainer()
                        val center = Offset(container.width / 2f, container.height / 2f)
                        val newScale = (curScale * zoom).coerceIn(WEBTOON_MIN_SCALE, WEBTOON_MAX_SCALE)
                        val ratio = newScale / curScale
                        val rel = centroid - center
                        val raw = rel + pan - (rel - curPan) * ratio
                        curScale = newScale
                        curPan = if (newScale <= 1.01f) {
                            Offset.Zero
                        } else {
                            clampWebtoonPan(raw, newScale, container)
                        }
                        onTransformChanged(curScale, curPan)
                    }
                    event.changes.forEach { it.consume() }
                } else if (!multiTouch) {
                    val change = event.changes.firstOrNull()
                    if (change != null) {
                        if (!dragged && (change.position - startPos).getDistance() > touchSlop) {
                            dragged = true
                            pendingTapJob?.cancel()
                            onUserManualScroll()
                        }
                        // Si está ampliado (> 1x), permitimos paneo horizontal fluido sin bloquear el scroll vertical del LazyColumn
                        if (dragged && getScale() > 1.02f) {
                            val delta = change.positionChange()
                            val container = getContainer()
                            curScale = getScale()
                            curPan = clampWebtoonPan(
                                Offset(getPan().x + delta.x, getPan().y),
                                curScale,
                                container
                            )
                            onTransformChanged(curScale, curPan)
                        }
                    }
                } else {
                    event.changes.forEach { it.consume() }
                }
            } while (event.changes.any { it.pressed })
        } finally {
            if (multiTouch) {
                onPinchStateChanged(false)
            }
        }

        if (!multiTouch && !dragged) {
            val activeTap = pendingTapJob
            if (activeTap != null && activeTap.isActive && (startPos - lastTapPos).getDistance() <= touchSlop * 4.5f) {
                activeTap.cancel()
                pendingTapJob = null
                onDoubleTap(startPos)
            } else {
                activeTap?.cancel()
                lastTapPos = startPos
                pendingTapJob = scope.launch {
                    delay(WEBTOON_DOUBLE_TAP_MS)
                    onTap()
                }
            }
        }
    }
}

private fun clampWebtoonPan(
    pan: Offset,
    scale: Float,
    container: Size
): Offset {
    if (container.width <= 0f || container.height <= 0f || scale <= 1.01f) return Offset.Zero
    val maxX = (container.width * (scale - 1f)) / 2f
    val maxY = (container.height * (scale - 1f)) / 2f
    return Offset(
        x = pan.x.coerceIn(-maxX, maxX),
        y = pan.y.coerceIn(-maxY, maxY)
    )
}
