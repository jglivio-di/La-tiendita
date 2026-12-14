package com.thehub.reader.ui

import android.app.Activity
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Brightness6
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.animation.core.tween
import androidx.compose.animation.animateColorAsState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.thehub.reader.model.AutoPlaySpeed
import com.thehub.reader.model.ManualCameraTransform
import com.thehub.reader.model.PageReaderUiState
import com.thehub.reader.model.ReaderMode
import com.thehub.reader.model.ReaderSettings
import com.thehub.reader.model.ReadingDirection
import com.thehub.reader.model.ViewStyleMode
import com.thehub.reader.ui.theme.LaTienditaColors
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun ComicReaderScreen(
    state: PageReaderUiState,
    onBackToLibrary: () -> Unit,
    onAdvanceStep: () -> Unit,
    onPreviousStep: () -> Unit,
    onNextPage: () -> Unit,
    onPreviousPage: () -> Unit,
    onPeekFullPageChange: (Boolean) -> Unit,
    onTogglePeekFullPage: () -> Unit,
    onToggleHud: () -> Unit,
    onSetHudVisible: (Boolean) -> Unit,
    onToggleDirection: () -> Unit,
    onCycleViewMode: () -> Unit,
    onSetViewMode: (ViewStyleMode) -> Unit,
    onToggleAutoPlay: () -> Unit,
    onStopAutoPlay: () -> Unit,
    onCycleAutoPlaySpeed: () -> Unit,
    onToggleDebugOverlay: () -> Unit,
    onJumpToPage: (Int) -> Unit,
    onScrubberPreview: (Int?) -> Unit,
    onUpdateSettings: ((ReaderSettings) -> ReaderSettings) -> Unit,
    onDismissGestureHint: () -> Unit,
    onDismissError: () -> Unit,
    onPinchPause: (ManualCameraTransform) -> Unit,
    onResumeFromPinch: (Boolean) -> Unit,
    onAutoPlayTick: (Long, Float) -> Unit,
    onRequestHighResRegion: (Rect?, Int, Int, Long) -> Unit,
    onWebtoonVisiblePageChanged: (Int) -> Unit,
    onLoadWebtoonPage: suspend (Int) -> ImageBitmap?,
    onPrefetchWebtoonWindow: (Int) -> Unit,
    getCachedPageAspectRatio: (Int) -> Float,
    modifier: Modifier = Modifier
) {
    BackHandler(onBack = onBackToLibrary)

    val view = LocalView.current
    val activity = view.context as? Activity
    val isWebtoon = state.viewMode == ViewStyleMode.WEBTOON

    // Modo inmersivo real: oculta barras del sistema cuando el HUD no está visible
    LaunchedEffect(state.showHud) {
        val window = activity?.window ?: return@LaunchedEffect
        val controller = WindowCompat.getInsetsController(window, view)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (state.showHud) {
            controller.show(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    // Brillo independiente del lector (restaura el brillo del sistema al salir)
    LaunchedEffect(state.settings.readerBrightness) {
        val window = activity?.window ?: return@LaunchedEffect
        val lp = window.attributes
        lp.screenBrightness = if (state.settings.readerBrightness < 0f) {
            WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        } else {
            state.settings.readerBrightness.coerceIn(0.05f, 1.0f)
        }
        window.attributes = lp
    }

    DisposableEffect(Unit) {
        onDispose {
            val window = activity?.window ?: return@onDispose
            val controller = WindowCompat.getInsetsController(window, view)
            controller.show(WindowInsetsCompat.Type.systemBars())
            val lp = window.attributes
            lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            window.attributes = lp
        }
    }

    var showSettingsSheet by remember { mutableStateOf(false) }
    var dragValue by remember(state.pageIndex) { mutableStateOf<Float?>(null) }

    // Auto-oculta el HUD tras 4.2 s de inactividad (si no está arrastrando o con ajustes abiertos)
    LaunchedEffect(state.showHud, dragValue, showSettingsSheet, state.currentStepIndex, state.pageIndex) {
        if (state.showHud && dragValue == null && !showSettingsSheet) {
            delay(4200L)
            onSetHudVisible(false)
        }
    }

    // Auto-descarta la guía gestual silenciosa tras 4.5 s
    LaunchedEffect(state.showGestureHint) {
        if (state.showGestureHint) {
            delay(4500L)
            onDismissGestureHint()
        }
    }

    // Modo inmersivo: fondo que hace crossfade a negro/blanco según la luminancia del borde de la región
    val immersive = state.settings.immersiveMode && !isWebtoon
    var bgLuma by remember { mutableFloatStateOf(-1f) }
    LaunchedEffect(state.pageBitmap, state.currentStep, state.steps, immersive) {
        bgLuma = if (immersive) {
            withContext(Dispatchers.Default) {
                AdaptiveBackground.sampleLuminance(state.pageBitmap, state.steps, state.currentStep)
            }
        } else {
            -1f
        }
    }
    val adaptiveBg by animateColorAsState(
        targetValue = if (bgLuma < 0f) LaTienditaColors.CanvasBackground else AdaptiveBackground.colorFor(bgLuma),
        animationSpec = tween(durationMillis = if (state.settings.reduceMotion) 0 else 450),
        label = "adaptiveBackground"
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(adaptiveBg)
    ) {
        if (isWebtoon) {
            WebtoonReaderView(
                state = state,
                onToggleHud = onToggleHud,
                onDismissHint = onDismissGestureHint,
                onStopAutoPlay = onStopAutoPlay,
                onVisiblePageChanged = onWebtoonVisiblePageChanged,
                onLoadPageBitmap = onLoadWebtoonPage,
                onPrefetchWindow = onPrefetchWebtoonWindow,
                getCachedPageAspectRatio = getCachedPageAspectRatio,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            val bitmap = state.pageBitmap
            if (bitmap != null) {
                ComicReaderCanvas(
                    pageBitmap = bitmap,
                    state = state,
                    onAdvanceStep = onAdvanceStep,
                    onPreviousStep = onPreviousStep,
                    onNextPage = onNextPage,
                    onPreviousPage = onPreviousPage,
                    onPeekFullPageChange = onPeekFullPageChange,
                    onToggleHud = onToggleHud,
                    onDismissHint = onDismissGestureHint,
                    onPinchPause = onPinchPause,
                    onResumeFromPinch = onResumeFromPinch,
                    onAutoPlayTick = onAutoPlayTick,
                    onRequestHighResRegion = onRequestHighResRegion,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        // Indicador sutil de progreso superior (en modo inmersivo solo con el HUD visible)
        if (state.totalPages > 1 && (!immersive || state.showHud)) {
            LinearProgressIndicator(
                progress = { (state.pageIndex + 1f) / state.totalPages },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .height(2.dp),
                color = LaTienditaColors.AccentGold.copy(alpha = 0.65f),
                trackColor = Color.Transparent
            )
        }

        if (!isWebtoon && state.isLoadingPage && state.pageBitmap == null) {
            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.Center),
                color = LaTienditaColors.AccentGold
            )
        }

        if (!isWebtoon && state.isPeekingFullPage) {
            Surface(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .systemBarsPadding()
                    .padding(top = 12.dp),
                shape = RoundedCornerShape(50),
                color = LaTienditaColors.HudGlass,
                border = BorderStroke(1.dp, LaTienditaColors.AccentGold.copy(alpha = 0.45f))
            ) {
                Text(
                    text = "Vistazo de página completa",
                    color = LaTienditaColors.AccentGold,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                )
            }
        }

        // Pill de Zoom Libre HD (modos paginados) - tocá aquí o doble tap para salir
        if (!isWebtoon && state.mode is ReaderMode.FreePinchPaused) {
            Surface(
                onClick = { onResumeFromPinch(false) },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .systemBarsPadding()
                    .padding(top = 12.dp),
                shape = RoundedCornerShape(50),
                color = LaTienditaColors.HudGlass,
                border = BorderStroke(1.dp, LaTienditaColors.BorderSubtle)
            ) {
                Text(
                    text = if (state.highResPatch != null) {
                        "Zoom HD • Doble tap o tocá aquí para salir"
                    } else {
                        "Zoom libre • Doble tap o tocá aquí para salir"
                    },
                    color = LaTienditaColors.TextPrimary,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                )
            }
        }

        // Acceso directo discreto al menú / HUD (evita depender solo del tap central)
        if (!state.showHud && !state.isPeekingFullPage) {
            Surface(
                onClick = onToggleHud,
                shape = RoundedCornerShape(50),
                color = Color.Black.copy(alpha = 0.42f),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f)),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .systemBarsPadding()
                    .padding(top = 12.dp, end = 12.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Menu,
                    contentDescription = "Abrir menú",
                    tint = Color.White.copy(alpha = 0.85f),
                    modifier = Modifier
                        .padding(8.dp)
                        .size(20.dp)
                )
            }
        }

        // Guía gestual silenciosa de primera vez
        AnimatedVisibility(
            visible = state.showGestureHint && !state.showHud,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .systemBarsPadding()
                .padding(horizontal = 20.dp, vertical = 22.dp)
        ) {
            GestureOnboardingBanner(
                direction = state.direction,
                isWebtoon = isWebtoon,
                onDismiss = onDismissGestureHint
            )
        }

        state.errorMessage?.let { message ->
            Surface(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(24.dp),
                shape = RoundedCornerShape(18.dp),
                color = LaTienditaColors.SurfaceCard,
                border = BorderStroke(1.dp, LaTienditaColors.ErrorRed.copy(alpha = 0.6f))
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    horizontalAlignment = Alignment.End
                ) {
                    Text(
                        text = message,
                        color = LaTienditaColors.TextPrimary,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.fillMaxWidth()
                    )
                    TextButton(onClick = onDismissError) {
                        Text("Cerrar")
                    }
                }
            }
        }

        val autoPlayState = state.mode as? ReaderMode.AutoPlay
        if (autoPlayState != null) {
            if (!isWebtoon) {
                if (!immersive || state.showHud) LinearProgressIndicator(
                    progress = { autoPlayState.progress },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(3.dp),
                    color = LaTienditaColors.AccentGold,
                    trackColor = Color.White.copy(alpha = 0.16f)
                )
            } else if (!state.showHud) {
                Surface(
                    onClick = onCycleAutoPlaySpeed,
                    shape = RoundedCornerShape(50),
                    color = LaTienditaColors.HudGlass,
                    border = BorderStroke(1.dp, LaTienditaColors.AccentGold.copy(alpha = 0.45f)),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .systemBarsPadding()
                        .padding(end = 14.dp, bottom = 14.dp)
                ) {
                    Text(
                        text = "Auto-scroll ${autoPlayState.speed.label} ↻",
                        style = MaterialTheme.typography.labelSmall,
                        color = LaTienditaColors.AccentGold,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }
        }

        // HUD Contextual (Top Bar + Floating Minimalist Bottom Bar)
        AnimatedVisibility(
            visible = state.showHud,
            enter = fadeIn() + slideInVertically { -it / 6 },
            exit = fadeOut() + slideOutVertically { -it / 6 },
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            ReaderTopBar(
                title = state.comicTitle,
                pageIndex = state.pageIndex,
                totalPages = state.totalPages,
                stepIndex = state.currentStepIndex,
                totalSteps = state.steps.size,
                viewMode = state.viewMode,
                visualProfileLabel = state.visualProfile.summaryLabel,
                isPeekingFullPage = state.isPeekingFullPage,
                onBackClick = onBackToLibrary,
                onTogglePeekClick = onTogglePeekFullPage,
                onOpenSettingsClick = { showSettingsSheet = true }
            )
        }

        AnimatedVisibility(
            visible = state.showHud,
            enter = fadeIn() + slideInVertically { it / 4 },
            exit = fadeOut() + slideOutVertically { it / 4 },
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .systemBarsPadding()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Previsualización en miniatura al arrastrar el scrubber
                val previewPage = state.scrubberPreviewPage
                if (previewPage != null) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = LaTienditaColors.HudGlass,
                        border = BorderStroke(1.dp, LaTienditaColors.BorderSubtle),
                        shadowElevation = 8.dp
                    ) {
                        Column(
                            modifier = Modifier.padding(8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .width(88.dp)
                                    .aspectRatio(0.68f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(LaTienditaColors.SurfaceCard),
                                contentAlignment = Alignment.Center
                            ) {
                                val thumb = state.scrubberPreviewBitmap
                                if (thumb != null) {
                                    Image(
                                        bitmap = thumb,
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                } else {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(20.dp),
                                        strokeWidth = 2.dp,
                                        color = LaTienditaColors.AccentGold
                                    )
                                }
                            }
                            Text(
                                text = "Pág. ${previewPage + 1} / ${state.totalPages}",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                color = LaTienditaColors.AccentGold
                            )
                        }
                    }
                }

                // Barra inferior flotante minimalista
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = LaTienditaColors.HudGlass,
                    border = BorderStroke(1.dp, LaTienditaColors.BorderSubtle),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val shownPage = dragValue?.roundToInt() ?: (state.pageIndex + 1)
                        val progressSubtitle = if (isWebtoon) {
                            "Página $shownPage / ${state.totalPages} · Scroll continuo"
                        } else {
                            "Página $shownPage / ${state.totalPages} · Viñeta ${state.currentStepIndex + 1} / ${state.steps.size}"
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = progressSubtitle,
                                style = MaterialTheme.typography.labelMedium,
                                color = LaTienditaColors.TextPrimary
                            )
                            Text(
                                text = "${((shownPage.toFloat() / state.totalPages.coerceAtLeast(1)) * 100f).roundToInt()}%",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                color = LaTienditaColors.AccentGold
                            )
                        }

                        if (state.totalPages > 1) {
                            Slider(
                                value = dragValue ?: (state.pageIndex + 1).toFloat(),
                                onValueChange = { raw ->
                                    dragValue = raw
                                    onScrubberPreview(raw.roundToInt() - 1)
                                },
                                onValueChangeFinished = {
                                    dragValue?.let { onJumpToPage(it.roundToInt() - 1) }
                                    dragValue = null
                                },
                                valueRange = 1f..state.totalPages.toFloat(),
                                colors = SliderDefaults.colors(
                                    thumbColor = LaTienditaColors.AccentGold,
                                    activeTrackColor = LaTienditaColors.AccentGold,
                                    inactiveTrackColor = Color.White.copy(alpha = 0.16f)
                                ),
                                modifier = Modifier.height(28.dp)
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (isWebtoon) {
                                HudActionChip(
                                    icon = Icons.Rounded.SwapVert,
                                    label = "Vertical ↓",
                                    active = true,
                                    onClick = onCycleViewMode
                                )
                            } else {
                                HudActionChip(
                                    icon = Icons.Rounded.SwapHoriz,
                                    label = if (state.direction == ReadingDirection.RTL) "Manga RTL" else "Cómic LTR",
                                    active = state.direction == ReadingDirection.RTL,
                                    onClick = onToggleDirection
                                )
                            }
                            HudActionChip(
                                icon = Icons.Rounded.AutoAwesome,
                                label = state.viewMode.label,
                                active = state.viewMode == ViewStyleMode.GUIDED || state.viewMode == ViewStyleMode.WEBTOON,
                                onClick = onCycleViewMode
                            )
                            HudActionChip(
                                icon = if (autoPlayState != null) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                label = autoPlayState?.speed?.label ?: "Auto",
                                active = autoPlayState != null,
                                onClick = onToggleAutoPlay
                            )
                            if (autoPlayState != null) {
                                Surface(
                                    onClick = onCycleAutoPlaySpeed,
                                    shape = RoundedCornerShape(10.dp),
                                    color = LaTienditaColors.AccentGold.copy(alpha = 0.18f),
                                    border = BorderStroke(1.dp, LaTienditaColors.AccentGold.copy(alpha = 0.45f))
                                ) {
                                    Text(
                                        text = "Vel.",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = LaTienditaColors.AccentGold,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
                                    )
                                }
                            }
                            HudActionChip(
                                icon = Icons.Rounded.Tune,
                                label = "Ajustes",
                                active = showSettingsSheet,
                                onClick = { showSettingsSheet = true }
                            )
                        }
                    }
                }
            }
        }
    }

    if (showSettingsSheet) {
        ReaderSettingsSheet(
            viewMode = state.viewMode,
            settings = state.settings,
            showDebugOverlay = state.showDebugOverlay,
            onSelectViewMode = onSetViewMode,
            onUpdateSettings = onUpdateSettings,
            onToggleDebugOverlay = onToggleDebugOverlay,
            onDismiss = { showSettingsSheet = false }
        )
    }
}

@Composable
private fun ReaderTopBar(
    title: String,
    pageIndex: Int,
    totalPages: Int,
    stepIndex: Int,
    totalSteps: Int,
    viewMode: ViewStyleMode,
    visualProfileLabel: String = "",
    isPeekingFullPage: Boolean,
    onBackClick: () -> Unit,
    onTogglePeekClick: () -> Unit,
    onOpenSettingsClick: () -> Unit
) {
    val isWebtoon = viewMode == ViewStyleMode.WEBTOON
    val profileSuffix = if (visualProfileLabel.isNotBlank()) " · $visualProfileLabel" else ""
    val subtitle = if (isWebtoon) {
        "Pág. ${pageIndex + 1}/$totalPages · Modo Webtoon$profileSuffix"
    } else {
        "Pág. ${pageIndex + 1}/$totalPages · Paso ${stepIndex + 1}/$totalSteps · ${viewMode.label}$profileSuffix"
    }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = LaTienditaColors.HudGlass,
        border = BorderStroke(1.dp, LaTienditaColors.BorderSubtle),
        modifier = Modifier
            .fillMaxWidth()
            .systemBarsPadding()
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            IconButton(onClick = onBackClick) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "Volver a estantería",
                    tint = LaTienditaColors.TextPrimary
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = LaTienditaColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = LaTienditaColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (!isWebtoon) {
                IconButton(onClick = onTogglePeekClick) {
                    Icon(
                        imageVector = if (isPeekingFullPage) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                        contentDescription = "Vistazo de página completa",
                        tint = if (isPeekingFullPage) LaTienditaColors.AccentGold else LaTienditaColors.TextPrimary
                    )
                }
            }
            IconButton(onClick = onOpenSettingsClick) {
                Icon(
                    imageVector = Icons.Rounded.Tune,
                    contentDescription = "Ajustes de lectura",
                    tint = LaTienditaColors.AccentGold
                )
            }
        }
    }
}

@Composable
private fun HudActionChip(
    icon: ImageVector,
    label: String,
    active: Boolean,
    onClick: () -> Unit
) {
    val bg = if (active) LaTienditaColors.AccentGold.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.06f)
    val fg = if (active) LaTienditaColors.AccentGold else LaTienditaColors.TextPrimary
    val border = if (active) LaTienditaColors.AccentGold.copy(alpha = 0.45f) else LaTienditaColors.BorderSubtle

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = bg,
        border = BorderStroke(1.dp, border)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = fg,
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = fg,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun GestureOnboardingBanner(
    direction: ReadingDirection,
    isWebtoon: Boolean,
    onDismiss: () -> Unit
) {
    val primaryLine = if (isWebtoon) {
        "Deslizá arriba/abajo para leer  ·  Tap: Menú"
    } else {
        val leftLabel = if (direction == ReadingDirection.RTL) "← Avanzar" else "← Volver"
        val rightLabel = if (direction == ReadingDirection.RTL) "Volver →" else "Avanzar →"
        "$leftLabel  ·  Deslizá ↕ o botón Menú  ·  $rightLabel"
    }
    Surface(
        onClick = onDismiss,
        shape = RoundedCornerShape(16.dp),
        color = LaTienditaColors.HudGlass,
        border = BorderStroke(1.dp, LaTienditaColors.BorderSubtle)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.TouchApp,
                contentDescription = null,
                tint = LaTienditaColors.AccentGold,
                modifier = Modifier.size(20.dp)
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = primaryLine,
                    style = MaterialTheme.typography.labelMedium,
                    color = LaTienditaColors.TextPrimary
                )
                Text(
                    text = "Doble tap o pellizco para zoom HD",
                    style = MaterialTheme.typography.labelSmall,
                    color = LaTienditaColors.TextSecondary
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun ReaderSettingsSheet(
    viewMode: ViewStyleMode,
    settings: ReaderSettings,
    showDebugOverlay: Boolean,
    onSelectViewMode: (ViewStyleMode) -> Unit,
    onUpdateSettings: ((ReaderSettings) -> ReaderSettings) -> Unit,
    onToggleDebugOverlay: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = LaTienditaColors.SurfaceBase,
        contentColor = LaTienditaColors.TextPrimary
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = "Ajustes de lectura",
                style = MaterialTheme.typography.titleLarge,
                color = LaTienditaColors.TextPrimary
            )

            // Selector directo de modo de lectura (incluye modo opcional Webtoon)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "Modo de lectura",
                    style = MaterialTheme.typography.bodyMedium,
                    color = LaTienditaColors.TextPrimary
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ViewStyleMode.entries.forEach { mode ->
                        FilterChip(
                            selected = viewMode == mode,
                            onClick = { onSelectViewMode(mode) },
                            label = { Text(mode.label) }
                        )
                    }
                }
            }

            if (viewMode == ViewStyleMode.WEBTOON) {
                SettingSliderItem(
                    label = "Separación entre páginas (Webtoon)",
                    valueText = if (settings.webtoonPageGapDp < 0.5f) "Continuo (0 dp)" else "${settings.webtoonPageGapDp.roundToInt()} dp",
                    value = settings.webtoonPageGapDp,
                    range = 0f..24f,
                    onValueChange = { v -> onUpdateSettings { it.copy(webtoonPageGapDp = v) } }
                )
            } else {
                // Oscurecimiento del fondo
                SettingSliderItem(
                    label = "Oscurecimiento del fondo",
                    valueText = "${(settings.dimIntensity * 100).roundToInt()}%",
                    value = settings.dimIntensity,
                    range = 0.15f..0.75f,
                    onValueChange = { v -> onUpdateSettings { it.copy(dimIntensity = v) } }
                )

                // Desenfoque del fondo
                SettingSliderItem(
                    label = "Desenfoque de fondo",
                    valueText = "${settings.blurRadiusDp.roundToInt()} dp",
                    value = settings.blurRadiusDp,
                    range = 0f..16f,
                    onValueChange = { v -> onUpdateSettings { it.copy(blurRadiusDp = v) } }
                )

                // Margen de zoom en globos
                SettingSliderItem(
                    label = "Ampliación máxima en globos",
                    valueText = String.format(Locale.US, "%.2fx", settings.bubbleMaxZoom),
                    value = settings.bubbleMaxZoom,
                    range = 1.4f..2.5f,
                    onValueChange = { v -> onUpdateSettings { it.copy(bubbleMaxZoom = v) } }
                )
            }

            // Modo inmersivo
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Modo inmersivo (fondo adaptativo, micro-paneo)",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = { onUpdateSettings { it.copy(immersiveMode = !it.immersiveMode) } },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Text(if (settings.immersiveMode) "Activado" else "Desactivado")
                }
            }

            // Brillo independiente
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val isCustomBrightness = settings.readerBrightness >= 0f
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Brightness6,
                            contentDescription = null,
                            tint = LaTienditaColors.AccentGold,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "Brillo propio del lector",
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    TextButton(
                        onClick = {
                            onUpdateSettings {
                                it.copy(readerBrightness = if (isCustomBrightness) -1f else 0.7f)
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text(if (isCustomBrightness) "Usar sistema" else "Fijar brillo")
                    }
                }
                if (isCustomBrightness) {
                    Slider(
                        value = settings.readerBrightness.coerceIn(0.05f, 1f),
                        onValueChange = { v -> onUpdateSettings { it.copy(readerBrightness = v) } },
                        valueRange = 0.05f..1f
                    )
                }
            }

            // Velocidad base del Auto-Play
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = if (viewMode == ViewStyleMode.WEBTOON) "Velocidad de auto-scroll" else "Velocidad base del Auto-Play",
                    style = MaterialTheme.typography.bodyMedium,
                    color = LaTienditaColors.TextPrimary
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AutoPlaySpeed.entries.forEach { speed ->
                        FilterChip(
                            selected = settings.defaultAutoPlaySpeed == speed,
                            onClick = { onUpdateSettings { it.copy(defaultAutoPlaySpeed = speed) } },
                            label = { Text(speed.label) }
                        )
                    }
                }
            }

            // Reducir animaciones
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Reducir animaciones", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Salto directo sin spring (ideal en pantallas e-ink / NXTPAPER)",
                        style = MaterialTheme.typography.labelSmall,
                        color = LaTienditaColors.TextSecondary
                    )
                }
                Switch(
                    checked = settings.reduceMotion,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(reduceMotion = checked) } }
                )
            }

            // Ver detección IA (solo relevante en modos con detección)
            if (viewMode != ViewStyleMode.WEBTOON) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.BugReport,
                            contentDescription = null,
                            tint = LaTienditaColors.AccentCyan,
                            modifier = Modifier.size(18.dp)
                        )
                        Text("Ver contornos de detección", style = MaterialTheme.typography.bodyMedium)
                    }
                    Switch(
                        checked = showDebugOverlay,
                        onCheckedChange = { onToggleDebugOverlay() }
                    )
                }
            }

            Button(
                onClick = onDismiss,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Listo")
            }
        }
    }
}

@Composable
private fun SettingSliderItem(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(text = label, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                color = LaTienditaColors.AccentGold
            )
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onValueChange,
            valueRange = range
        )
    }
}
