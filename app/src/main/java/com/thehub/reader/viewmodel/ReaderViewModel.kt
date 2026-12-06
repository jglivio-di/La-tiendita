package com.thehub.reader.viewmodel

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.thehub.reader.model.AutoPlaySpeed
import com.thehub.reader.model.CameraStep
import com.thehub.reader.model.DetectedBubble
import com.thehub.reader.model.DetectedPanel
import com.thehub.reader.model.ManualCameraTransform
import com.thehub.reader.model.PageReaderUiState
import com.thehub.reader.model.ReaderMode
import com.thehub.reader.model.ReadingDirection
import com.thehub.reader.cache.AnalysisCache
import com.thehub.reader.prefs.ReaderPreferences
import com.thehub.reader.render.HighResRegionCapableSource
import com.thehub.reader.render.HighResRegionRenderer
import com.thehub.reader.vision.ReadingOrderSorter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

interface ComicPageSource {
    val title: String

    /** Identificador estable del cómic (para recordar la página). Por defecto, el título. */
    val id: String get() = title
    val pageCount: Int
    val defaultDirection: ReadingDirection
    suspend fun loadPageBitmap(pageIndex: Int): ImageBitmap

    /** Libera recursos (archivos temporales, ZipFile). */
    fun close() {}
}

interface PageVisionAnalyzer {
    suspend fun analyzePage(
        pageIndex: Int,
        bitmap: ImageBitmap
    ): Pair<List<DetectedPanel>, List<DetectedBubble>>
}

/** Página apaisada (ancho / alto) a partir de la cual se considera doble. */
private const val SPREAD_RATIO = 1.2f

class ReaderViewModel(
    initialSource: ComicPageSource,
    private val visionAnalyzer: PageVisionAnalyzer,
    private val prefs: ReaderPreferences? = null,
    private val analysisCache: AnalysisCache? = null
) : ViewModel() {

    private var pageSource: ComicPageSource = initialSource
    private val regionRenderer = HighResRegionRenderer()

    private val _uiState = MutableStateFlow(
        PageReaderUiState(
            comicTitle = pageSource.title,
            totalPages = pageSource.pageCount,
            direction = pageSource.defaultDirection
        )
    )
    val uiState: StateFlow<PageReaderUiState> = _uiState.asStateFlow()

    private val pageDetectionsCache = mutableMapOf<Int, Pair<List<DetectedPanel>, List<DetectedBubble>>>()
    private val pageBitmapCache = mutableMapOf<Int, ImageBitmap>()

    private var loadJob: Job? = null
    private var openJob: Job? = null
    private var prefetchJob: Job? = null
    private var regionJob: Job? = null
    private var resumeToAutoPlaySpeed: AutoPlaySpeed? = null

    init {
        _uiState.update {
            it.copy(
                reduceMotion = prefs?.reduceMotion ?: false,
                splitSpreads = prefs?.splitSpreads ?: true
            )
        }
        loadPage(initialPageIndex = 0, startAtLastStep = false)
    }

    fun setComicSource(newSource: ComicPageSource) {
        loadJob?.cancel()
        prefetchJob?.cancel()
        regionJob?.cancel()
        pageDetectionsCache.clear()
        pageBitmapCache.clear()
        regionRenderer.clear()
        resumeToAutoPlaySpeed = null
        val oldSource = pageSource
        pageSource = newSource
        if (oldSource !== newSource) oldSource.close()

        _uiState.value = PageReaderUiState(
            comicTitle = newSource.title,
            totalPages = newSource.pageCount,
            direction = newSource.defaultDirection,
            reduceMotion = prefs?.reduceMotion ?: false,
            splitSpreads = prefs?.splitSpreads ?: true
        )
        val startPage = prefs?.lastPage(newSource.id, newSource.pageCount) ?: 0
        val startStep = prefs?.lastStep(newSource.id, newSource.pageCount, startPage)
        loadPage(initialPageIndex = startPage, startAtLastStep = false, initialStep = startStep)
    }

    /**
     * Solicita el renderizado a resolución nativa 1:1 para una región normalizada [normalizedRect]
     * de la página actual (usado al enfocar viñetas, agrandar globos o hacer pinch-to-zoom).
     */
    fun onRequestHighResRegion(
        normalizedRect: Rect?,
        targetWidthPx: Int,
        targetHeightPx: Int,
        debounceMs: Long = 0L
    ) {
        regionJob?.cancel()
        val hdSource = pageSource as? HighResRegionCapableSource
        if (normalizedRect == null || hdSource == null) {
            if (_uiState.value.highResPatch != null) {
                _uiState.update { it.copy(highResPatch = null) }
            }
            return
        }

        val currentPage = _uiState.value.pageIndex
        val sourceId = pageSource.id
        regionJob = viewModelScope.launch {
            if (debounceMs > 0L) delay(debounceMs)
            val patch = regionRenderer.renderRegion(
                sourceId = sourceId,
                pageIndex = currentPage,
                source = hdSource,
                normalizedRect = normalizedRect,
                targetWidthPx = targetWidthPx,
                targetHeightPx = targetHeightPx
            )
            if (_uiState.value.pageIndex == currentPage) {
                _uiState.update { it.copy(highResPatch = patch) }
            }
        }
    }

    /** Salto directo a una página desde el slider del HUD. */
    fun onJumpToPage(page: Int) {
        val target = page.coerceIn(0, (pageSource.pageCount - 1).coerceAtLeast(0))
        if (target != _uiState.value.pageIndex) {
            loadPage(initialPageIndex = target, startAtLastStep = false)
        }
    }

    fun onToggleReduceMotion() {
        val newValue = !_uiState.value.reduceMotion
        prefs?.reduceMotion = newValue
        _uiState.update { it.copy(reduceMotion = newValue) }
    }

    fun openComic(loader: suspend () -> ComicPageSource) {
        openJob?.cancel()
        openJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoadingPage = true, errorMessage = null) }
            try {
                setComicSource(loader())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isLoadingPage = false,
                        errorMessage = e.message ?: "No se pudo abrir el archivo"
                    )
                }
            }
        }
    }

    override fun onCleared() {
        regionRenderer.clear()
        pageSource.close()
        (visionAnalyzer as? java.io.Closeable)?.close()
        super.onCleared()
    }

    fun loadPage(initialPageIndex: Int, startAtLastStep: Boolean = false, initialStep: Int? = null) {
        val targetPage = initialPageIndex.coerceIn(0, (pageSource.pageCount - 1).coerceAtLeast(0))
        prefs?.savePosition(pageSource.id, pageSource.pageCount, targetPage, initialStep ?: 0)
        loadJob?.cancel()
        regionJob?.cancel()
        loadJob = viewModelScope.launch {
            _uiState.update { state ->
                state.copy(
                    pageIndex = targetPage,
                    highResPatch = null,
                    isLoadingPage = true,
                    errorMessage = null,
                    steps = listOf(CameraStep.FullPage),
                    currentStepIndex = 0
                )
            }

            try {
                val bitmap = getOrLoadBitmap(targetPage)
                val (panels, bubbles) = getOrAnalyzeDetections(targetPage, bitmap)

                val currentDirection = _uiState.value.direction
                val steps = withContext(Dispatchers.Default) {
                    buildSteps(bitmap, panels, bubbles, currentDirection)
                }

                val lastIndex = (steps.size - 1).coerceAtLeast(0)
                val resolvedStepIndex = when {
                    initialStep != null -> initialStep.coerceIn(0, lastIndex)
                    startAtLastStep -> lastIndex
                    else -> 0
                }

                _uiState.update { state ->
                    state.copy(
                        pageIndex = targetPage,
                        pageBitmap = bitmap,
                        highResPatch = null,
                        isLoadingPage = false,
                        steps = steps,
                        currentStepIndex = resolvedStepIndex
                    )
                }

                persistPosition()
                prefetchNextPage(targetPage + 1)
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                _uiState.update {
                    it.copy(isLoadingPage = false, errorMessage = "Sin memoria al cargar la página ${targetPage + 1}")
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isLoadingPage = false,
                        errorMessage = "No se pudo cargar la página ${targetPage + 1}: ${e.message ?: "error desconocido"}"
                    )
                }
            }
        }
    }

    fun onAdvanceStep() {
        val state = _uiState.value
        if (state.isLoadingPage) return

        val nextStepIndex = state.currentStepIndex + 1
        if (nextStepIndex < state.steps.size) {
            _uiState.update {
                it.copy(
                    currentStepIndex = nextStepIndex,
                    mode = resetAutoPlayProgressIfActive(it.mode)
                )
            }
            persistPosition()
        } else if (state.pageIndex + 1 < state.totalPages) {
            loadPage(initialPageIndex = state.pageIndex + 1, startAtLastStep = false)
        } else {
            if (state.mode is ReaderMode.AutoPlay) {
                _uiState.update { it.copy(mode = ReaderMode.Guided) }
            }
        }
    }

    fun onPreviousStep() {
        val state = _uiState.value
        if (state.isLoadingPage) return

        val prevStepIndex = state.currentStepIndex - 1
        if (prevStepIndex >= 0) {
            _uiState.update {
                it.copy(
                    currentStepIndex = prevStepIndex,
                    mode = resetAutoPlayProgressIfActive(it.mode)
                )
            }
            persistPosition()
        } else if (state.pageIndex - 1 >= 0) {
            loadPage(initialPageIndex = state.pageIndex - 1, startAtLastStep = true)
        }
    }

    fun onToggleHud() {
        _uiState.update { it.copy(showHud = !it.showHud) }
    }

    fun onToggleDebugOverlay() {
        _uiState.update { it.copy(showDebugOverlay = !it.showDebugOverlay) }
    }

    fun onToggleDirection() {
        val state = _uiState.value
        val newDirection = if (state.direction == ReadingDirection.LTR) {
            ReadingDirection.RTL
        } else {
            ReadingDirection.LTR
        }

        val cached = pageDetectionsCache[state.pageIndex]
        if (cached != null && state.pageBitmap != null) {
            viewModelScope.launch(Dispatchers.Default) {
                val reorderedSteps = buildSteps(state.pageBitmap!!, cached.first, cached.second, newDirection)
                _uiState.update {
                    it.copy(
                        direction = newDirection,
                        steps = reorderedSteps,
                        currentStepIndex = 0
                    )
                }
                persistPosition()
            }
        } else {
            _uiState.update { it.copy(direction = newDirection) }
        }
    }

    fun onToggleSplitSpreads() {
        val newValue = !(prefs?.splitSpreads ?: true)
        prefs?.splitSpreads = newValue
        val state = _uiState.value
        _uiState.update { it.copy(splitSpreads = newValue) }
        val cached = pageDetectionsCache[state.pageIndex]
        val bitmap = state.pageBitmap
        if (cached != null && bitmap != null) {
            viewModelScope.launch(Dispatchers.Default) {
                val steps = buildSteps(bitmap, cached.first, cached.second, state.direction)
                _uiState.update { it.copy(steps = steps, currentStepIndex = 0) }
                persistPosition()
            }
        }
    }

    /** Pasos de cámara de la página; las páginas apaisadas se dividen en mitades si está activado. */
    private fun buildSteps(
        bitmap: ImageBitmap,
        panels: List<DetectedPanel>,
        bubbles: List<DetectedBubble>,
        direction: ReadingDirection
    ): List<CameraStep> {
        val split = (prefs?.splitSpreads ?: true) && bitmap.width > bitmap.height * SPREAD_RATIO
        val layout = ReadingOrderSorter.sortPage(panels, bubbles, direction, splitSpread = split)
        return ReadingOrderSorter.buildCameraSteps(layout)
    }

    private fun persistPosition() {
        val s = _uiState.value
        prefs?.savePosition(pageSource.id, pageSource.pageCount, s.pageIndex, s.currentStepIndex)
    }

    fun onToggleAutoPlay() {
        _uiState.update { state ->
            when (state.mode) {
                is ReaderMode.AutoPlay -> {
                    resumeToAutoPlaySpeed = null
                    state.copy(mode = ReaderMode.Guided)
                }
                is ReaderMode.Guided -> {
                    state.copy(mode = ReaderMode.AutoPlay(speed = AutoPlaySpeed.NORMAL))
                }
                is ReaderMode.FreePinchPaused -> {
                    val speed = resumeToAutoPlaySpeed ?: AutoPlaySpeed.NORMAL
                    resumeToAutoPlaySpeed = null
                    state.copy(mode = ReaderMode.AutoPlay(speed = speed))
                }
            }
        }
    }

    fun onCycleAutoPlaySpeed() {
        _uiState.update { state ->
            val currentAuto = state.mode as? ReaderMode.AutoPlay ?: return@update state
            state.copy(
                mode = currentAuto.copy(
                    speed = currentAuto.speed.next(),
                    progress = 0f
                )
            )
        }
    }

    fun onAutoPlayTick(remainingMs: Long, progress: Float) {
        _uiState.update { state ->
            val currentAuto = state.mode as? ReaderMode.AutoPlay ?: return@update state
            state.copy(
                mode = currentAuto.copy(
                    remainingMillis = remainingMs,
                    progress = progress
                )
            )
        }
    }

    fun onPinchPause(transform: ManualCameraTransform) {
        _uiState.update { state ->
            if (state.mode is ReaderMode.AutoPlay) {
                resumeToAutoPlaySpeed = state.mode.speed
            }
            state.copy(mode = ReaderMode.FreePinchPaused(transform))
        }
    }

    fun onResumeFromPinch(advanceAfterResume: Boolean) {
        val savedAutoSpeed = resumeToAutoPlaySpeed
        resumeToAutoPlaySpeed = null

        _uiState.update { state ->
            val restoredMode = if (savedAutoSpeed != null) {
                ReaderMode.AutoPlay(speed = savedAutoSpeed)
            } else {
                ReaderMode.Guided
            }
            state.copy(mode = restoredMode)
        }

        if (advanceAfterResume) {
            onAdvanceStep()
        }
    }

    private fun resetAutoPlayProgressIfActive(mode: ReaderMode): ReaderMode =
        if (mode is ReaderMode.AutoPlay) {
            mode.copy(progress = 0f, remainingMillis = 0L)
        } else {
            mode
        }

    private suspend fun getOrLoadBitmap(pageIndex: Int): ImageBitmap {
        pageBitmapCache[pageIndex]?.let { return it }
        val loaded = withContext(Dispatchers.IO) {
            pageSource.loadPageBitmap(pageIndex)
        }
        pageBitmapCache.keys.filter { kotlin.math.abs(it - pageIndex) > 1 }
            .forEach { pageBitmapCache.remove(it) }
        pageBitmapCache[pageIndex] = loaded
        return loaded
    }

    private suspend fun getOrAnalyzeDetections(
        pageIndex: Int,
        bitmap: ImageBitmap
    ): Pair<List<DetectedPanel>, List<DetectedBubble>> {
        pageDetectionsCache[pageIndex]?.let { return it }
        val comicId = pageSource.id
        val pageCount = pageSource.pageCount
        // Caché en disco: no se re-analiza al reabrir y los pasos salen idénticos
        analysisCache?.let { cache ->
            val cached = withContext(Dispatchers.IO) { cache.load(comicId, pageCount, pageIndex) }
            if (cached != null) {
                pageDetectionsCache[pageIndex] = cached
                return cached
            }
        }
        val result = withContext(Dispatchers.Default) {
            visionAnalyzer.analyzePage(pageIndex, bitmap)
        }
        pageDetectionsCache[pageIndex] = result
        analysisCache?.let { cache ->
            withContext(Dispatchers.IO) { cache.save(comicId, pageCount, pageIndex, result) }
        }
        return result
    }

    private fun prefetchNextPage(nextPageIndex: Int) {
        if (nextPageIndex !in 0 until pageSource.pageCount) return
        prefetchJob?.cancel()
        prefetchJob = viewModelScope.launch {
            try {
                val nextBitmap = getOrLoadBitmap(nextPageIndex)
                getOrAnalyzeDetections(nextPageIndex, nextBitmap)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // El prefetch es opcional
            }
        }
    }
}
