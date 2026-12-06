package com.thehub.reader.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.thehub.reader.model.PageReaderUiState
import com.thehub.reader.model.ReaderMode
import com.thehub.reader.viewmodel.ReaderViewModel
import kotlin.math.roundToInt

@Composable
fun ComicReaderScreen(
    viewModel: ReaderViewModel,
    onOpenCbzClick: () -> Unit,
    onLoadDemoClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsState()

    ComicReaderScreenContent(
        state = state,
        onAdvanceStep = viewModel::onAdvanceStep,
        onPreviousStep = viewModel::onPreviousStep,
        onToggleHud = viewModel::onToggleHud,
        onToggleDirection = viewModel::onToggleDirection,
        onToggleAutoPlay = viewModel::onToggleAutoPlay,
        onCycleAutoPlaySpeed = viewModel::onCycleAutoPlaySpeed,
        onToggleDebugOverlay = viewModel::onToggleDebugOverlay,
        onJumpToPage = viewModel::onJumpToPage,
        onToggleReduceMotion = viewModel::onToggleReduceMotion,
        onToggleSplitSpreads = viewModel::onToggleSplitSpreads,
        onOpenCbzClick = onOpenCbzClick,
        onLoadDemoClick = onLoadDemoClick,
        onPinchPause = viewModel::onPinchPause,
        onResumeFromPinch = viewModel::onResumeFromPinch,
        onAutoPlayTick = viewModel::onAutoPlayTick,
        onRequestHighResRegion = viewModel::onRequestHighResRegion,
        modifier = modifier
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ComicReaderScreenContent(
    state: PageReaderUiState,
    onAdvanceStep: () -> Unit,
    onPreviousStep: () -> Unit,
    onToggleHud: () -> Unit,
    onToggleDirection: () -> Unit,
    onToggleAutoPlay: () -> Unit,
    onCycleAutoPlaySpeed: () -> Unit,
    onToggleDebugOverlay: () -> Unit,
    onJumpToPage: (Int) -> Unit,
    onToggleReduceMotion: () -> Unit,
    onToggleSplitSpreads: () -> Unit,
    onOpenCbzClick: () -> Unit,
    onLoadDemoClick: () -> Unit,
    onPinchPause: (com.thehub.reader.model.ManualCameraTransform) -> Unit,
    onResumeFromPinch: (Boolean) -> Unit,
    onAutoPlayTick: (Long, Float) -> Unit,
    onRequestHighResRegion: (Rect?, Int, Int, Long) -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xFF101012))
    ) {
        val bitmap = state.pageBitmap
        if (bitmap != null) {
            ComicReaderCanvas(
                pageBitmap = bitmap,
                state = state,
                onAdvanceStep = onAdvanceStep,
                onPreviousStep = onPreviousStep,
                onToggleHud = onToggleHud,
                onPinchPause = onPinchPause,
                onResumeFromPinch = onResumeFromPinch,
                onAutoPlayTick = onAutoPlayTick,
                onRequestHighResRegion = onRequestHighResRegion,
                onSwipePage = { delta -> onJumpToPage(state.pageIndex + delta) },
                modifier = Modifier.fillMaxSize()
            )
        }

        if (state.totalPages > 1) {
            LinearProgressIndicator(
                progress = { (state.pageIndex + 1f) / state.totalPages },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .height(2.dp),
                color = Color.White.copy(alpha = 0.55f),
                trackColor = Color.Transparent
            )
        }

        if (state.isLoadingPage && bitmap == null) {
            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.Center),
                color = Color.White
            )
        }

        if (state.mode is ReaderMode.FreePinchPaused) {
            Surface(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 20.dp),
                shape = RoundedCornerShape(50),
                color = Color.Black.copy(alpha = 0.72f)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = if (state.highResPatch != null) {
                            "Zoom libre HD • Tocá para retomar"
                        } else {
                            "Zoom libre • Tocá para retomar"
                        },
                        color = Color.White,
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
        }

        state.errorMessage?.let { message ->
            Surface(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(24.dp),
                shape = RoundedCornerShape(16.dp),
                color = Color(0xE6B3261E)
            ) {
                Text(
                    text = message,
                    color = Color.White,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(16.dp)
                )
            }
        }

        val autoPlayState = state.mode as? ReaderMode.AutoPlay
        if (autoPlayState != null) {
            LinearProgressIndicator(
                progress = { autoPlayState.progress },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(3.dp),
                color = Color(0xFFFFD54F),
                trackColor = Color.White.copy(alpha = 0.18f)
            )
        }

        AnimatedVisibility(
            visible = state.showHud,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize()
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(16.dp),
                    shape = RoundedCornerShape(16.dp),
                    color = Color(0xE61C1C20)
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        var dragValue by remember(state.pageIndex) { mutableStateOf<Float?>(null) }
                        val shownPage = dragValue?.roundToInt() ?: (state.pageIndex + 1)
                        Text(
                            text = "${state.comicTitle} • Pág. $shownPage/${state.totalPages} • Paso ${state.currentStepIndex + 1}/${state.steps.size}",
                            color = Color.White,
                            style = MaterialTheme.typography.labelLarge
                        )
                        if (state.totalPages > 1) {
                            Slider(
                                value = dragValue ?: (state.pageIndex + 1).toFloat(),
                                onValueChange = { dragValue = it },
                                onValueChangeFinished = {
                                    dragValue?.let { onJumpToPage(it.roundToInt() - 1) }
                                    dragValue = null
                                },
                                valueRange = 1f..state.totalPages.toFloat()
                            )
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            FilledTonalButton(onClick = onOpenCbzClick) {
                                Text("Abrir CBZ / CBR")
                            }
                            FilledTonalButton(onClick = onLoadDemoClick) {
                                Text("Demo")
                            }
                            FilledTonalButton(onClick = onToggleDirection) {
                                Text("Sentido: ${state.direction.name}")
                            }
                            FilledTonalButton(onClick = onToggleAutoPlay) {
                                Text(if (autoPlayState != null) "Pausar Auto" else "Auto-Play")
                            }
                            if (autoPlayState != null) {
                                FilledTonalButton(onClick = onCycleAutoPlaySpeed) {
                                    Text(autoPlayState.speed.label)
                                }
                            }
                            FilledTonalButton(onClick = onToggleSplitSpreads) {
                                Text(if (state.splitSpreads) "Páginas dobles: divididas" else "Páginas dobles: enteras")
                            }
                            FilledTonalButton(onClick = onToggleReduceMotion) {
                                Text(if (state.reduceMotion) "Animaciones: reducidas" else "Animaciones: normales")
                            }
                            FilledTonalButton(onClick = onToggleDebugOverlay) {
                                Text(if (state.showDebugOverlay) "Ocultar Cajas" else "Ver Detección")
                            }
                        }
                    }
                }
            }
        }
    }
}
