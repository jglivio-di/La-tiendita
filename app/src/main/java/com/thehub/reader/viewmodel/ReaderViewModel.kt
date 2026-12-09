package com.thehub.reader.viewmodel

import android.content.Context
import android.util.LruCache
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.thehub.reader.library.ComicLibraryRepository
import com.thehub.reader.model.AppScreen
import com.thehub.reader.model.AutoPlaySpeed
import com.thehub.reader.model.CameraStep
import com.thehub.reader.model.CameraStepIterator
import com.thehub.reader.model.DetectedBubble
import com.thehub.reader.model.DetectedPanel
import com.thehub.reader.model.LibraryComicEntry
import com.thehub.reader.model.ManualCameraTransform
import com.thehub.reader.model.PageReaderUiState
import com.thehub.reader.model.ReaderModeState
import com.thehub.reader.model.ReaderSettings
import com.thehub.reader.model.ReadingDirection
import com.thehub.reader.model.ViewStyleMode
import com.thehub.reader.prefs.ReaderPreferences
import com.thehub.reader.render.DirectHighResRegionCapableSource
import com.thehub.reader.render.HighResRegionCapableSource
import com.thehub.reader.render.HighResRegionRenderer
import com.thehub.reader.source.DemoSampleComicSource
import com.thehub.reader.vision.CachedPageVisionAnalyzer
import com.thehub.reader.vision.ReadingOrderSorter
import com.thehub.reader.vision.VisionDiskCache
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
    val id: String get() = title
    val fingerprint: String get() = id
    val formatLabel: String get() = "CBZ"
    val pageCount: Int
    val defaultDirection: ReadingDirection
    suspend fun loadPageBitmap(pageIndex: Int): ImageBitmap
    suspend fun loadThumbnailBitmap(pageIndex: Int, maxSidePx: Int = 260): ImageBitmap? = null
    fun close() {}
}

interface PageVisionAnalyzer {
    suspend fun analyzePage(
        pageIndex: Int,
        bitmap: ImageBitmap
    ): Pair<List<DetectedPanel>, List<DetectedBubble>>
}

class ReaderViewModel(
    initialSource: ComicPageSource,
    private val visionAnalyzer: PageVisionAnalyzer,
    private val prefs: ReaderPreferences? = null,
    private val libraryRepo: ComicLibraryRepository? = null,
    private val visionDiskCache: VisionDiskCache? = null,
    appContext: Context? = null,
    private val onDirectionChanged: ((ReadingDirection) -> Unit)? = null
) : ViewModel() {

    private var pageSource: ComicPageSource = initialSource
    private val regionRenderer = HighResRegionRenderer(appContext)
    private var activeUriString: String = ""

    // Iterator (GoF) para recorrer CameraStep y State Machine (GoF) para transiciones de ReaderMode
    private val stepIterator = CameraStepIterator()
    private var modeState: ReaderModeState = ReaderModeState.GuidedState

    // Decorator (GoF): si el analizador recibido aún no tiene caché multinivel, lo envolvemos aquí
    private val effectiveVisionAnalyzer: PageVisionAnalyzer =
        if (visionAnalyzer is CachedPageVisionAnalyzer) {
            visionAnalyzer
        } else {
            CachedPageVisionAnalyzer(
                delegate = visionAnalyzer,
                diskCache = visionDiskCache,
                fingerprintProvider = { pageSource.fingerprint }
            )
        }

    private val _uiState = MutableStateFlow(
        PageReaderUiState(
            activeScreen = AppScreen.LIBRARY,
            comicTitle = pageSource.title,
            totalPages = pageSource.pageCount,
            direction = pageSource.defaultDirection,
            viewMode = prefs?.viewMode ?: ViewStyleMode.GUIDED,
            settings = prefs?.loadSettings() ?: ReaderSettings()
        )
    )
    val uiState: StateFlow<PageReaderUiState> = _uiState.asStateFlow()

    private val pageDetectionsCache = LruCache<Int, Pair<List<DetectedPanel>, List<DetectedBubble>>>(24)
    private val pageBitmapCache = mutableMapOf<Int, ImageBitmap>()
    private val thumbnailCache = LruCache<Int, ImageBitmap>(16)

    private var loadJob: Job? = null
    private var openJob: Job? = null
    private var prefetchJob: Job? = null
    private var regionJob: Job? = null
    private var previewJob: Job? = null

    init {
        onDirectionChanged?.invoke(pageSource.defaultDirection)
        viewModelScope.launch {
            val items = libraryRepo?.getAll().orEmpty()
            _uiState.update { it.copy(libraryComics = items) }
        }
    }

    fun openDemoComic(demoSource: ComicPageSource) {
        activeUriString = ""
        setComicSource(demoSource, persistToLibrary = false)
    }

    fun openComic(
        uriString: String = "",
        loader: suspend (onProgress: (String) -> Unit) -> ComicPageSource
    ) {
        openJob?.cancel()
        openJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isOpeningComic = true,
                    openingStatusText = "Preparando archivo...",
                    errorMessage = null
                )
            }
            try {
                val source = loader { status ->
                    _uiState.update { s -> s.copy(openingStatusText = status) }
                }
                activeUriString = uriString
                setComicSource(source, persistToLibrary = uriString.isNotBlank())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isOpeningComic = false,
                        openingStatusText = null,
                        errorMessage = e.message ?: "No se pudo abrir el archivo"
                    )
                }
            }
        }
    }

    fun setComicSource(newSource: ComicPageSource, persistToLibrary: Boolean = false) {
        loadJob?.cancel()
        prefetchJob?.cancel()
        regionJob?.cancel()
        previewJob?.cancel()
        pageDetectionsCache.evictAll()
        pageBitmapCache.clear()
        thumbnailCache.evictAll()
        regionRenderer.clear()

        val oldSource = pageSource
        pageSource = newSource
        if (oldSource !== newSource) oldSource.close()

        onDirectionChanged?.invoke(newSource.defaultDirection)
        modeState = ReaderModeState.GuidedState
        stepIterator.replaceSteps(listOf(CameraStep.FullPage), preserveIndex = false)

        val startPage = prefs?.lastPage(newSource.id, newSource.pageCount) ?: 0
        val startStep = prefs?.lastStep(newSource.id, newSource.pageCount) ?: 0
        val showHint = prefs?.hasSeenGestureHint == false
        val savedSettings = prefs?.loadSettings() ?: _uiState.value.settings
        val savedViewMode = prefs?.viewMode ?: _uiState.value.viewMode

        _uiState.update {
            it.copy(
                activeScreen = AppScreen.READER,
                isOpeningComic = false,
                openingStatusText = null,
                comicTitle = newSource.title,
                pageIndex = startPage,
                totalPages = newSource.pageCount,
                pageBitmap = null,
                highResPatch = null,
                scrubberPreviewPage = null,
                scrubberPreviewBitmap = null,
                direction = newSource.defaultDirection,
                viewMode = savedViewMode,
                steps = stepIterator.allSteps,
                currentStepIndex = stepIterator.currentIndex,
                isPeekingFullPage = false,
                mode = modeState.uiMode,
                showHud = false,
                showGestureHint = showHint,
                errorMessage = null,
                settings = savedSettings
            )
        }

        if (persistToLibrary && libraryRepo != null && activeUriString.isNotBlank()) {
            viewModelScope.launch {
                val cover = newSource.loadThumbnailBitmap(0, 360)
                    ?: runCatching { newSource.loadPageBitmap(0) }.getOrNull()
                val updated = libraryRepo.upsertComic(
                    id = newSource.id,
                    uriString = activeUriString,
                    title = newSource.title,
                    totalPages = newSource.pageCount,
                    lastPage = startPage,
                    direction = newSource.defaultDirection,
                    formatLabel = newSource.formatLabel,
                    coverBitmap = cover
                )
                _uiState.update { it.copy(libraryComics = updated) }
            }
        }

        loadPage(initialPageIndex = startPage, startAtLastStep = false, restoredStepIndex = startStep)
    }

    fun onBackToLibrary() {
        loadJob?.cancel()
        prefetchJob?.cancel()
        regionJob?.cancel()
        previewJob?.cancel()
        pageBitmapCache.clear()
        thumbnailCache.evictAll()
        regionRenderer.clear()
        modeState = ReaderModeState.GuidedState

        _uiState.update {
            it.copy(
                activeScreen = AppScreen.LIBRARY,
                pageBitmap = null,
                highResPatch = null,
                scrubberPreviewPage = null,
                scrubberPreviewBitmap = null,
                showHud = false,
                mode = modeState.uiMode,
                errorMessage = null
            )
        }
        viewModelScope.launch {
            val items = libraryRepo?.getAll().orEmpty()
            _uiState.update { it.copy(libraryComics = items) }
        }
    }

    fun onRemoveLibraryEntry(entry: LibraryComicEntry) {
        viewModelScope.launch {
            val updated = libraryRepo?.removeComic(entry.id).orEmpty()
            (effectiveVisionAnalyzer as? CachedPageVisionAnalyzer)?.deletePersistedComic(entry.id)
                ?: visionDiskCache?.deleteComicCache(entry.id)
            _uiState.update { it.copy(libraryComics = updated) }
        }
    }

    fun onDismissError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun onDismissGestureHint() {
        prefs?.hasSeenGestureHint = true
        _uiState.update { it.copy(showGestureHint = false) }
    }

    fun onRequestHighResRegion(
        normalizedRect: Rect?,
        targetWidthPx: Int,
        targetHeightPx: Int,
        debounceMs: Long = 0L
    ) {
        regionJob?.cancel()
        val supportsHd = pageSource is HighResRegionCapableSource ||
            pageSource is DirectHighResRegionCapableSource
        if (normalizedRect == null || !supportsHd) {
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
                source = pageSource,
                normalizedRect = normalizedRect,
                targetWidthPx = targetWidthPx,
                targetHeightPx = targetHeightPx
            )
            if (_uiState.value.pageIndex == currentPage) {
                _uiState.update { it.copy(highResPatch = patch) }
            }
        }
    }

    fun onScrubberPreview(pageIndex: Int?) {
        previewJob?.cancel()
        if (pageIndex == null) {
            _uiState.update { it.copy(scrubberPreviewPage = null, scrubberPreviewBitmap = null) }
            return
        }
        val target = pageIndex.coerceIn(0, (pageSource.pageCount - 1).coerceAtLeast(0))
        thumbnailCache.get(target)?.let { cached ->
            _uiState.update { it.copy(scrubberPreviewPage = target, scrubberPreviewBitmap = cached) }
            return
        }
        _uiState.update { it.copy(scrubberPreviewPage = target) }
        previewJob = viewModelScope.launch {
            delay(55L)
            val thumb = pageSource.loadThumbnailBitmap(target, 220)
                ?: pageBitmapCache[target]
            if (thumb != null) {
                thumbnailCache.put(target, thumb)
            }
            if (_uiState.value.scrubberPreviewPage == target) {
                _uiState.update { it.copy(scrubberPreviewBitmap = thumb) }
            }
        }
    }

    fun onJumpToPage(page: Int) {
        val target = page.coerceIn(0, (pageSource.pageCount - 1).coerceAtLeast(0))
        _uiState.update { it.copy(scrubberPreviewPage = null, scrubberPreviewBitmap = null) }
        if (target != _uiState.value.pageIndex) {
            loadPage(initialPageIndex = target, startAtLastStep = false)
        }
    }

    fun onCycleViewMode() {
        val next = when (_uiState.value.viewMode) {
            ViewStyleMode.GUIDED -> ViewStyleMode.PANELS_ONLY
            ViewStyleMode.PANELS_ONLY -> ViewStyleMode.FULL_PAGE
            ViewStyleMode.FULL_PAGE -> ViewStyleMode.GUIDED
        }
        onSetViewMode(next)
    }

    fun onSetViewMode(newMode: ViewStyleMode) {
        prefs?.viewMode = newMode
        val state = _uiState.value
        val cached = pageDetectionsCache.get(state.pageIndex)
        if (cached != null) {
            viewModelScope.launch(Dispatchers.Default) {
                val aspect = state.pageBitmap?.let { it.width.toFloat() / it.height.coerceAtLeast(1).toFloat() } ?: 0.67f
                val rebuiltSteps = if (pageSource is DemoSampleComicSource && state.pageIndex == 0) {
                    listOf(CameraStep.FullPage)
                } else {
                    val layout = ReadingOrderSorter.sortPage(cached.first, cached.second, state.direction, aspect)
                    ReadingOrderSorter.buildCameraSteps(layout, newMode, isCoverPage = (state.pageIndex == 0))
                }
                stepIterator.replaceSteps(rebuiltSteps, preserveIndex = true)
                _uiState.update {
                    it.copy(
                        viewMode = newMode,
                        steps = stepIterator.allSteps,
                        currentStepIndex = stepIterator.currentIndex
                    )
                }
            }
        } else {
            _uiState.update { it.copy(viewMode = newMode) }
        }
    }

    fun onUpdateSettings(transform: (ReaderSettings) -> ReaderSettings) {
        val updated = transform(_uiState.value.settings)
        prefs?.saveSettings(updated)
        modeState = modeState.onSettingsSpeedChanged(updated.defaultAutoPlaySpeed)
        _uiState.update { state ->
            state.copy(settings = updated, mode = modeState.uiMode)
        }
    }

    fun onToggleReduceMotion() {
        onUpdateSettings { it.copy(reduceMotion = !it.reduceMotion) }
    }

    override fun onCleared() {
        regionRenderer.clear()
        pageSource.close()
        (effectiveVisionAnalyzer as? java.io.Closeable)?.close()
        super.onCleared()
    }

    fun loadPage(
        initialPageIndex: Int,
        startAtLastStep: Boolean = false,
        restoredStepIndex: Int? = null
    ) {
        val targetPage = initialPageIndex.coerceIn(0, (pageSource.pageCount - 1).coerceAtLeast(0))
        prefs?.saveLastPage(pageSource.id, pageSource.pageCount, targetPage)
        if (restoredStepIndex == null) {
            prefs?.saveLastStep(pageSource.id, pageSource.pageCount, 0)
        }
        if (activeUriString.isNotBlank() && libraryRepo != null) {
            viewModelScope.launch {
                val updated = libraryRepo.updateProgress(pageSource.id, targetPage, _uiState.value.direction)
                _uiState.update { it.copy(libraryComics = updated) }
            }
        }

        loadJob?.cancel()
        regionJob?.cancel()
        stepIterator.replaceSteps(listOf(CameraStep.FullPage), preserveIndex = false)

        loadJob = viewModelScope.launch {
            _uiState.update { state ->
                state.copy(
                    pageIndex = targetPage,
                    highResPatch = null,
                    isPeekingFullPage = false,
                    isLoadingPage = true,
                    errorMessage = null,
                    steps = stepIterator.allSteps,
                    currentStepIndex = stepIterator.currentIndex
                )
            }

            try {
                val bitmap = getOrLoadBitmap(targetPage)
                val (panels, bubbles) = getOrAnalyzeDetections(targetPage, bitmap)

                val currentDirection = _uiState.value.direction
                val currentViewMode = _uiState.value.viewMode
                val aspect = bitmap.width.toFloat() / bitmap.height.coerceAtLeast(1).toFloat()
                val steps = withContext(Dispatchers.Default) {
                    if (pageSource is DemoSampleComicSource && targetPage == 0) {
                        listOf(CameraStep.FullPage)
                    } else {
                        val layout = ReadingOrderSorter.sortPage(panels, bubbles, currentDirection, aspect)
                        ReadingOrderSorter.buildCameraSteps(layout, currentViewMode, isCoverPage = (targetPage == 0))
                    }
                }

                stepIterator.replaceSteps(
                    newSteps = steps,
                    preserveIndex = false,
                    startAtLast = startAtLastStep
                )
                if (restoredStepIndex != null) {
                    stepIterator.jumpTo(restoredStepIndex)
                }
                prefs?.saveLastStep(pageSource.id, pageSource.pageCount, stepIterator.currentIndex)

                _uiState.update { state ->
                    state.copy(
                        pageIndex = targetPage,
                        pageBitmap = bitmap,
                        highResPatch = null,
                        isLoadingPage = false,
                        steps = stepIterator.allSteps,
                        currentStepIndex = stepIterator.currentIndex
                    )
                }

                prefetchNextPage(targetPage + 1)
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                pageBitmapCache.clear()
                regionRenderer.clear()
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

    fun onNextPage() {
        val state = _uiState.value
        if (state.isLoadingPage) return
        if (state.pageIndex + 1 < state.totalPages) {
            loadPage(initialPageIndex = state.pageIndex + 1, startAtLastStep = false)
        }
    }

    fun onPreviousPage() {
        val state = _uiState.value
        if (state.isLoadingPage) return
        if (state.pageIndex - 1 >= 0) {
            loadPage(initialPageIndex = state.pageIndex - 1, startAtLastStep = false)
        }
    }

    fun onSetPeekingFullPage(peeking: Boolean) {
        _uiState.update { it.copy(isPeekingFullPage = peeking) }
    }

    fun onTogglePeekFullPage() {
        _uiState.update { it.copy(isPeekingFullPage = !it.isPeekingFullPage) }
    }

    fun onAdvanceStep() {
        val state = _uiState.value
        if (state.isLoadingPage) return

        if (stepIterator.next() != null) {
            prefs?.saveLastStep(pageSource.id, pageSource.pageCount, stepIterator.currentIndex)
            modeState = modeState.onStepChanged()
            _uiState.update {
                it.copy(
                    currentStepIndex = stepIterator.currentIndex,
                    isPeekingFullPage = false,
                    mode = modeState.uiMode
                )
            }
        } else if (state.pageIndex + 1 < state.totalPages) {
            loadPage(initialPageIndex = state.pageIndex + 1, startAtLastStep = false)
        } else {
            modeState = modeState.onEndOfComicReached()
            _uiState.update { it.copy(mode = modeState.uiMode) }
        }
    }

    fun onPreviousStep() {
        val state = _uiState.value
        if (state.isLoadingPage) return

        if (stepIterator.previous() != null) {
            prefs?.saveLastStep(pageSource.id, pageSource.pageCount, stepIterator.currentIndex)
            modeState = modeState.onStepChanged()
            _uiState.update {
                it.copy(
                    currentStepIndex = stepIterator.currentIndex,
                    isPeekingFullPage = false,
                    mode = modeState.uiMode
                )
            }
        } else if (state.pageIndex - 1 >= 0) {
            loadPage(initialPageIndex = state.pageIndex - 1, startAtLastStep = true)
        }
    }

    fun onSetHudVisible(visible: Boolean) {
        _uiState.update {
            it.copy(
                showHud = visible,
                scrubberPreviewPage = if (visible) it.scrubberPreviewPage else null,
                scrubberPreviewBitmap = if (visible) it.scrubberPreviewBitmap else null
            )
        }
    }

    fun onToggleHud() {
        onSetHudVisible(!_uiState.value.showHud)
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
        onDirectionChanged?.invoke(newDirection)

        if (activeUriString.isNotBlank() && libraryRepo != null) {
            viewModelScope.launch {
                val updated = libraryRepo.updateProgress(pageSource.id, state.pageIndex, newDirection)
                _uiState.update { it.copy(libraryComics = updated) }
            }
        }

        val cached = pageDetectionsCache.get(state.pageIndex)
        if (cached != null) {
            viewModelScope.launch(Dispatchers.Default) {
                val aspect = state.pageBitmap?.let { it.width.toFloat() / it.height.coerceAtLeast(1).toFloat() } ?: 0.67f
                val reorderedSteps = if (pageSource is DemoSampleComicSource && state.pageIndex == 0) {
                    listOf(CameraStep.FullPage)
                } else {
                    val layout = ReadingOrderSorter.sortPage(cached.first, cached.second, newDirection, aspect)
                    ReadingOrderSorter.buildCameraSteps(layout, state.viewMode, isCoverPage = (state.pageIndex == 0))
                }
                stepIterator.replaceSteps(reorderedSteps, preserveIndex = false)
                _uiState.update {
                    it.copy(
                        direction = newDirection,
                        steps = stepIterator.allSteps,
                        currentStepIndex = stepIterator.currentIndex
                    )
                }
            }
        } else {
            _uiState.update { it.copy(direction = newDirection) }
        }
    }

    fun onToggleAutoPlay() {
        modeState = modeState.onToggleAutoPlay(_uiState.value.settings.defaultAutoPlaySpeed)
        _uiState.update { it.copy(mode = modeState.uiMode) }
    }

    fun onCycleAutoPlaySpeed() {
        modeState = modeState.onCycleAutoPlaySpeed()
        _uiState.update { it.copy(mode = modeState.uiMode) }
    }

    fun onAutoPlayTick(remainingMs: Long, progress: Float) {
        modeState = modeState.onAutoPlayTick(remainingMs, progress)
        _uiState.update { it.copy(mode = modeState.uiMode) }
    }

    fun onPinchPause(transform: ManualCameraTransform) {
        modeState = modeState.onPinchPause(transform)
        _uiState.update { it.copy(mode = modeState.uiMode) }
    }

    fun onResumeFromPinch(advanceAfterResume: Boolean) {
        modeState = modeState.onResumeFromPinch()
        _uiState.update { it.copy(mode = modeState.uiMode) }
        if (advanceAfterResume) {
            onAdvanceStep()
        }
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
        pageDetectionsCache.get(pageIndex)?.let { return it }
        val result = effectiveVisionAnalyzer.analyzePage(pageIndex, bitmap)
        pageDetectionsCache.put(pageIndex, result)
        return result
    }

    private fun prefetchNextPage(nextPageIndex: Int) {
        if (nextPageIndex !in 0 until pageSource.pageCount) return
        prefetchJob?.cancel()
        prefetchJob = viewModelScope.launch {
            try {
                val nextBitmap = getOrLoadBitmap(nextPageIndex)
                getOrAnalyzeDetections(nextPageIndex, nextBitmap)
                val hdSource = pageSource as? HighResRegionCapableSource
                if (hdSource != null) {
                    regionRenderer.prewarmPage(pageSource.id, nextPageIndex, hdSource)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // El prefetch es opcional
            }
        }
    }
}
