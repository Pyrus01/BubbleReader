package com.bubblereader.ui.reader

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.bubblereader.BubbleReaderApplication
import com.bubblereader.comic.PageDimensions
import com.bubblereader.data.db.BubbleEntity
import com.bubblereader.data.db.ChapterEntity
import com.bubblereader.data.db.ComicEntity
import com.bubblereader.data.model.ProcessingStatus
import com.bubblereader.data.model.ReadingDirection
import com.bubblereader.data.model.ReadingMode
import com.bubblereader.data.repository.ComicRepository
import com.bubblereader.detection.BubbleSorter
import com.bubblereader.detection.ChapterDetector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class LoadedPageBitmap(
    val pageIndex: Int,
    val bitmap: Bitmap,
)

data class ChapterScanProgress(
    val scanned: Int,
    val total: Int,
)

class ReaderViewModel(
    application: Application,
    private val comicId: Long,
) : AndroidViewModel(application) {
    private val app: BubbleReaderApplication = application as BubbleReaderApplication
    private val comicRepository: ComicRepository = app.comicRepository

    val comic: StateFlow<ComicEntity?> = comicRepository.observeComic(comicId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), null)

    val bubblesByPage: StateFlow<Map<Int, List<BubbleEntity>>> = comicRepository.observeBubblesForComic(comicId)
        .map { bubbles ->
            bubbles.groupBy { it.pageIndex }
                .mapValues { (_, list) -> list.sortedBy { it.orderIndex } }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyMap())

    val chapters: StateFlow<List<ChapterEntity>> = comicRepository.observeChaptersForComic(comicId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyList())

    private val _chapterScanProgress = MutableStateFlow<ChapterScanProgress?>(null)
    val chapterScanProgress: StateFlow<ChapterScanProgress?> = _chapterScanProgress.asStateFlow()

    private val _currentPage = MutableStateFlow(0)
    val currentPage: StateFlow<Int> = _currentPage.asStateFlow()

    private val _activeBubbleIndex = MutableStateFlow(ReaderNavigator.OVERVIEW_BUBBLE_INDEX)
    val activeBubbleIndex: StateFlow<Int> = _activeBubbleIndex.asStateFlow()

    private val _readingMode = MutableStateFlow(ReadingMode.PAGED)
    val readingMode: StateFlow<ReadingMode> = _readingMode.asStateFlow()

    private val _webtoonSidePaddingFraction = MutableStateFlow(0f)
    val webtoonSidePaddingFraction: StateFlow<Float> = _webtoonSidePaddingFraction.asStateFlow()

    private val _webtoonPageGapEnabled = MutableStateFlow(false)
    val webtoonPageGapEnabled: StateFlow<Boolean> = _webtoonPageGapEnabled.asStateFlow()

    private val _pageDimensionsByPage = MutableStateFlow<Map<Int, PageDimensions>>(emptyMap())
    val pageDimensionsByPage: StateFlow<Map<Int, PageDimensions>> = _pageDimensionsByPage.asStateFlow()

    private val _webtoonJumpRequest = MutableStateFlow(WebtoonJumpRequest(0, 0))
    val webtoonJumpRequest: StateFlow<WebtoonJumpRequest> = _webtoonJumpRequest.asStateFlow()

    private val _bubbleZoomEnabled = MutableStateFlow(true)
    val bubbleZoomEnabled: StateFlow<Boolean> = _bubbleZoomEnabled.asStateFlow()

    private val _preferredMagnification = MutableStateFlow(DEFAULT_MAGNIFICATION)
    val preferredMagnification: StateFlow<Float> = _preferredMagnification.asStateFlow()

    private val _hudVisible = MutableStateFlow(false)
    val hudVisible: StateFlow<Boolean> = _hudVisible.asStateFlow()

    private val _loadedPageBitmap = MutableStateFlow<LoadedPageBitmap?>(null)
    val loadedPageBitmap: StateFlow<LoadedPageBitmap?> = _loadedPageBitmap.asStateFlow()

    private val _pageEdgeColors = MutableStateFlow<PageEdgeColors?>(null)
    val pageEdgeColors: StateFlow<PageEdgeColors?> = _pageEdgeColors.asStateFlow()

    private val _isPageLoading = MutableStateFlow(true)
    val isPageLoading: StateFlow<Boolean> = _isPageLoading.asStateFlow()

    private val _loadError = MutableStateFlow<String?>(null)
    val loadError: StateFlow<String?> = _loadError.asStateFlow()

    private var pageCache: PageBitmapCache? = null
    private var initializedFromComic: Boolean = false
    private var loadPageJob: Job? = null
    private var webtoonPersistPageJob: Job? = null
    private var chapterScanJob: Job? = null

    init {
        viewModelScope.launch {
            comic.collect { entity ->
                if (entity != null && !initializedFromComic) {
                    initializedFromComic = true
                    _loadError.value = null
                    pageCache?.close()
                    pageCache = null
                    val cacheResult = withContext(Dispatchers.IO) {
                        runCatching {
                            PageBitmapCache(entity.localFilePath, entity.format, app.cacheDir)
                        }
                    }
                    cacheResult.exceptionOrNull()?.let { err ->
                        if (err is CancellationException) throw err
                    }
                    val cache = cacheResult.getOrElse { err ->
                        _isPageLoading.value = false
                        _loadError.value = err.message?.takeIf { it.isNotBlank() }
                            ?: "Unable to open comic file."
                        return@collect
                    }
                    pageCache = cache
                    val totalPages = cache.pageCount.coerceAtLeast(entity.pageCount)
                    val startPage = entity.lastReadPage.coerceIn(0, (totalPages - 1).coerceAtLeast(0))
                    _readingMode.value = entity.readingMode
                    _currentPage.value = startPage
                    _webtoonJumpRequest.value = WebtoonJumpRequest(
                        pageIndex = startPage,
                        nonce = _webtoonJumpRequest.value.nonce + 1,
                    )
                    loadPage(startPage)
                    viewModelScope.launch {
                        val allDims = cache.loadAllPageDimensions()
                        if (allDims.isNotEmpty()) {
                            _pageDimensionsByPage.value = allDims
                        }
                    }
                    if (entity.processingStatus == ProcessingStatus.READY &&
                        entity.bubbleSortVersion < BubbleSorter.CURRENT_SORT_VERSION
                    ) {
                        viewModelScope.launch {
                            comicRepository.upgradeBubbleOrderingIfNeeded(entity, startPage)
                        }
                    }
                    if (totalPages >= 12) {
                        val scannedVersion = readChapterDetectorVersion(comicId)
                        val needsAutoScan = !entity.chaptersScanned ||
                            scannedVersion < ChapterDetector.CURRENT_DETECTOR_VERSION
                        if (needsAutoScan) {
                            val existingChapters = comicRepository.observeChaptersForComic(comicId).first()
                            val hasManualOrExact = existingChapters.any {
                                it.source == ChapterEntity.SOURCE_MANUAL ||
                                    it.source == ChapterEntity.SOURCE_METADATA ||
                                    it.source == ChapterEntity.SOURCE_FILENAME
                            }
                            if (hasManualOrExact) {
                                saveChapterDetectorVersion(comicId, ChapterDetector.CURRENT_DETECTOR_VERSION)
                            } else {
                                scanChapters()
                            }
                        }
                    }
                }
            }
        }
        viewModelScope.launch {
            bubblesByPage.collect {
                prewarmNextBubble(_currentPage.value, _activeBubbleIndex.value)
            }
        }
    }

    fun stepForward() {
        val totalPages = totalPageCount()
        if (totalPages <= 0) return
        val currentPageIdx = _currentPage.value
        val currentBubbleIdx = _activeBubbleIndex.value
        val nextPosition = ReaderNavigator.stepForward(
            currentPage = currentPageIdx,
            activeBubbleIndex = currentBubbleIdx,
            totalPages = totalPages,
            bubbleZoomEnabled = _bubbleZoomEnabled.value,
            currentPageBubbleCount = bubblesByPage.value[currentPageIdx]?.size ?: 0,
        )
        if (nextPosition.pageIndex == currentPageIdx &&
            nextPosition.activeBubbleIndex == currentBubbleIdx &&
            currentPageIdx >= totalPages - 1
        ) {
            markCompleted()
        }
        applyPosition(nextPosition)
    }

    fun stepBackward() {
        val nextPosition = ReaderNavigator.stepBackward(
            currentPage = _currentPage.value,
            activeBubbleIndex = _activeBubbleIndex.value,
            bubbleZoomEnabled = _bubbleZoomEnabled.value,
        )
        applyPosition(nextPosition)
    }

    fun jumpToPage(pageIndex: Int) {
        val total = totalPageCount()
        if (total <= 0) return
        val nextPosition = ReaderNavigator.jumpToPage(pageIndex, total)
        if (_readingMode.value == ReadingMode.WEBTOON) {
            _currentPage.value = nextPosition.pageIndex
            _activeBubbleIndex.value = ReaderNavigator.OVERVIEW_BUBBLE_INDEX
            _webtoonJumpRequest.value = WebtoonJumpRequest(
                pageIndex = nextPosition.pageIndex,
                nonce = _webtoonJumpRequest.value.nonce + 1,
            )
            pageCache?.getCachedEdgeColors(nextPosition.pageIndex)?.let {
                _pageEdgeColors.value = it
            }
            persistLastReadPageDebounced(nextPosition.pageIndex)
            return
        }
        applyPosition(nextPosition)
    }

    fun setReadingMode(mode: ReadingMode) {
        if (_readingMode.value == mode) return
        _activeBubbleIndex.value = ReaderNavigator.OVERVIEW_BUBBLE_INDEX
        _readingMode.value = mode
        viewModelScope.launch {
            comicRepository.updateReadingMode(comicId, mode)
        }
        val page = _currentPage.value
        if (mode == ReadingMode.WEBTOON) {
            _webtoonJumpRequest.value = WebtoonJumpRequest(
                pageIndex = page,
                nonce = _webtoonJumpRequest.value.nonce + 1,
            )
        } else {
            loadPage(page)
        }
    }

    fun toggleReadingMode() {
        val next = if (_readingMode.value == ReadingMode.PAGED) {
            ReadingMode.WEBTOON
        } else {
            ReadingMode.PAGED
        }
        setReadingMode(next)
    }

    fun setWebtoonSidePadding(fraction: Float) {
        _webtoonSidePaddingFraction.value = fraction.coerceIn(0f, MAX_WEBTOON_SIDE_PADDING)
    }

    fun toggleWebtoonPageGap() {
        _webtoonPageGapEnabled.value = !_webtoonPageGapEnabled.value
    }

    fun onWebtoonVisiblePageChanged(
        pageIndex: Int,
        slicesByPage: Map<Int, List<WebtoonSlice>>,
    ) {
        val total = totalPageCount()
        if (total <= 0) return
        val clamped = pageIndex.coerceIn(0, total - 1)
        val cache = pageCache
        if (_currentPage.value != clamped) {
            _currentPage.value = clamped
            persistLastReadPageDebounced(clamped)
        }
        cache?.prefetchWebtoonWindow(clamped, slicesByPage)
        val cachedEdge = cache?.getCachedEdgeColors(clamped)
        if (cachedEdge != null) {
            _pageEdgeColors.value = cachedEdge
        } else if (cache != null) {
            viewModelScope.launch {
                val bmp = cache.getCachedPage(clamped)
                if (bmp != null && !bmp.isRecycled && _currentPage.value == clamped) {
                    _pageEdgeColors.value = cache.getOrExtractEdgeColors(clamped, bmp)
                }
            }
        }
    }

    fun focusBubbleInWebtoon(pageIndex: Int, bubbleIndex: Int) {
        if (!_bubbleZoomEnabled.value) return
        val pageBubbles = bubblesByPage.value[pageIndex] ?: emptyList()
        if (bubbleIndex !in pageBubbles.indices) return
        _hudVisible.value = false
        val pageChanged = pageIndex != _currentPage.value
        _currentPage.value = pageIndex
        _activeBubbleIndex.value = bubbleIndex
        if (pageChanged) {
            persistLastReadPageDebounced(pageIndex)
        }
        val cache = pageCache ?: return
        viewModelScope.launch {
            val pageBitmap = cache.getOrLoadPage(pageIndex)
            if (pageBitmap != null && !pageBitmap.isRecycled && _currentPage.value == pageIndex) {
                _loadedPageBitmap.value = LoadedPageBitmap(pageIndex, pageBitmap)
                prewarmNextBubble(pageIndex, bubbleIndex, pageBitmap)
            }
        }
    }

    fun stepBubbleInWebtoon(forward: Boolean) {
        val page = _currentPage.value
        val activeIdx = _activeBubbleIndex.value
        val pageBubbles = bubblesByPage.value[page] ?: emptyList()
        if (forward) {
            val next = activeIdx + 1
            if (next in pageBubbles.indices) {
                focusBubbleInWebtoon(page, next)
                return
            }
            val total = totalPageCount()
            for (p in (page + 1) until total) {
                val nextPageBubbles = bubblesByPage.value[p] ?: emptyList()
                if (nextPageBubbles.isNotEmpty()) {
                    _webtoonJumpRequest.value = WebtoonJumpRequest(
                        pageIndex = p,
                        nonce = _webtoonJumpRequest.value.nonce + 1,
                    )
                    focusBubbleInWebtoon(p, 0)
                    return
                }
            }
            dismissActiveBubble()
            return
        }
        val prev = activeIdx - 1
        if (prev in pageBubbles.indices) {
            focusBubbleInWebtoon(page, prev)
            return
        }
        for (p in (page - 1) downTo 0) {
            val prevPageBubbles = bubblesByPage.value[p] ?: emptyList()
            if (prevPageBubbles.isNotEmpty()) {
                _webtoonJumpRequest.value = WebtoonJumpRequest(
                    pageIndex = p,
                    nonce = _webtoonJumpRequest.value.nonce + 1,
                )
                focusBubbleInWebtoon(p, prevPageBubbles.lastIndex)
                return
            }
        }
        dismissActiveBubble()
    }

    fun focusBubble(bubbleIndex: Int) {
        if (!_bubbleZoomEnabled.value) return
        val page = _currentPage.value
        val pageBubbles = bubblesByPage.value[page] ?: emptyList()
        if (bubbleIndex !in pageBubbles.indices) return
        if (_activeBubbleIndex.value == bubbleIndex) {
            dismissActiveBubble()
            return
        }
        _hudVisible.value = false
        _activeBubbleIndex.value = bubbleIndex
        prewarmNextBubble(page, bubbleIndex)
    }

    fun dismissActiveBubble() {
        if (_activeBubbleIndex.value != ReaderNavigator.OVERVIEW_BUBBLE_INDEX) {
            _activeBubbleIndex.value = ReaderNavigator.OVERVIEW_BUBBLE_INDEX
        }
    }

    fun toggleHud() {
        _hudVisible.value = !_hudVisible.value
    }

    fun hideHud() {
        if (_hudVisible.value) {
            _hudVisible.value = false
        }
    }

    fun toggleBubbleZoom() {
        val next = !_bubbleZoomEnabled.value
        _bubbleZoomEnabled.value = next
        if (!next) {
            _activeBubbleIndex.value = ReaderNavigator.OVERVIEW_BUBBLE_INDEX
        }
    }

    fun setMagnification(scale: Float) {
        _preferredMagnification.value = scale.coerceIn(MIN_MAGNIFICATION, MAX_MAGNIFICATION)
    }

    fun toggleReadingDirection() {
        val entity = comic.value ?: return
        val nextDirection = if (entity.readingDirection == ReadingDirection.LTR) {
            ReadingDirection.RTL
        } else {
            ReadingDirection.LTR
        }
        viewModelScope.launch {
            comicRepository.updateReadingDirectionAndResort(comicId, nextDirection)
            _activeBubbleIndex.value = ReaderNavigator.OVERVIEW_BUBBLE_INDEX
        }
    }

    fun getCachedPage(pageIndex: Int): Bitmap? = pageCache?.getCachedPage(pageIndex)

    suspend fun getOrLoadPage(pageIndex: Int): Bitmap? = pageCache?.getOrLoadPage(pageIndex)

    fun getCachedSlice(slice: WebtoonSlice): Bitmap? = pageCache?.getCachedSlice(slice)

    suspend fun getOrLoadSlice(slice: WebtoonSlice): Bitmap? = pageCache?.getOrLoadSlice(slice)

    fun getCachedBubbleCutout(bubbleId: Long): BubbleCutout? = pageCache?.getCachedBubbleCutout(bubbleId)

    suspend fun getOrExtractBubbleCutout(pageBitmap: Bitmap, bubble: BubbleEntity): BubbleCutout? {
        val cache = pageCache
        return if (cache != null) {
            cache.getOrExtractBubbleCutout(pageBitmap, bubble)
        } else {
            BubbleCutoutExtractor.extract(pageBitmap, bubble)
        }
    }

    fun totalPageCount(): Int = pageCache?.pageCount ?: comic.value?.pageCount ?: 0

    fun markCompleted() {
        if (comic.value?.isCompleted == true) return
        viewModelScope.launch {
            comicRepository.setComicCompleted(comicId, isCompleted = true)
        }
    }

    private fun persistLastReadPageDebounced(pageIndex: Int) {
        webtoonPersistPageJob?.cancel()
        webtoonPersistPageJob = viewModelScope.launch {
            delay(350L)
            comicRepository.updateLastReadPage(comicId, pageIndex)
            val total = totalPageCount()
            if (total > 1 && pageIndex >= total - 1 && comic.value?.isCompleted != true) {
                comicRepository.setComicCompleted(comicId, isCompleted = true)
            }
        }
    }

    private fun applyPosition(position: ReaderPosition) {
        if (position.pageIndex != _currentPage.value) {
            navigateToPage(position.pageIndex, position.activeBubbleIndex)
        } else {
            _activeBubbleIndex.value = position.activeBubbleIndex
            prewarmNextBubble(position.pageIndex, position.activeBubbleIndex)
        }
    }

    private fun navigateToPage(targetPage: Int, targetBubbleIndex: Int) {
        _currentPage.value = targetPage
        _activeBubbleIndex.value = targetBubbleIndex
        pageCache?.getCachedEdgeColors(targetPage)?.let {
            _pageEdgeColors.value = it
        }
        loadPage(targetPage)
        val total = totalPageCount()
        val reachedLastPage = total > 0 && targetPage >= total - 1
        viewModelScope.launch {
            comicRepository.updateLastReadPage(comicId, targetPage)
            if (reachedLastPage && comic.value?.isCompleted != true) {
                comicRepository.setComicCompleted(comicId, isCompleted = true)
            }
        }
    }

    private fun loadPage(pageIndex: Int) {
        val cache = pageCache ?: return
        loadPageJob?.cancel()
        loadPageJob = viewModelScope.launch {
            _isPageLoading.value = true
            val bitmap = cache.getOrLoadPage(pageIndex)
            val edgeColors = if (bitmap != null && !bitmap.isRecycled) {
                cache.getOrExtractEdgeColors(pageIndex, bitmap)
            } else {
                null
            }
            if (_currentPage.value == pageIndex) {
                _loadedPageBitmap.value = if (bitmap != null && !bitmap.isRecycled) {
                    LoadedPageBitmap(pageIndex, bitmap)
                } else {
                    null
                }
                if (edgeColors != null) {
                    _pageEdgeColors.value = edgeColors
                }
                _isPageLoading.value = false
                if (bitmap != null && !bitmap.isRecycled) {
                    prewarmNextBubble(pageIndex, _activeBubbleIndex.value, bitmap)
                }
                cache.prefetchAdjacent(pageIndex)
            }
        }
    }

    private fun prewarmNextBubble(
        pageIndex: Int,
        currentBubbleIndex: Int,
        explicitBitmap: Bitmap? = null,
    ) {
        if (!_bubbleZoomEnabled.value) return
        val cache = pageCache ?: return
        val bitmap = explicitBitmap ?: _loadedPageBitmap.value
            ?.takeIf { it.pageIndex == pageIndex }
            ?.bitmap
            ?: return
        if (bitmap.isRecycled || _currentPage.value != pageIndex) return
        val pageBubbles = bubblesByPage.value[pageIndex] ?: emptyList()
        val nextIndex = currentBubbleIndex + 1
        if (nextIndex in pageBubbles.indices) {
            cache.prewarmBubbleCutout(bitmap, pageBubbles[nextIndex])
        }
    }

    fun scanChapters() {
        if (chapterScanJob?.isActive == true) return
        chapterScanJob = viewModelScope.launch {
            _chapterScanProgress.value = ChapterScanProgress(0, totalPageCount().coerceAtLeast(1))
            try {
                val result = comicRepository.scanChaptersForComic(comicId) { scanned, total ->
                    _chapterScanProgress.value = ChapterScanProgress(scanned, total.coerceAtLeast(1))
                }
                if (result.isSuccess) {
                    saveChapterDetectorVersion(comicId, ChapterDetector.CURRENT_DETECTOR_VERSION)
                }
            } finally {
                _chapterScanProgress.value = null
            }
        }
    }

    private fun readChapterDetectorVersion(id: Long): Int {
        val prefs = app.getSharedPreferences(CHAPTER_SCAN_PREFS, Context.MODE_PRIVATE)
        return prefs.getInt("comic_$id", 0)
    }

    private fun saveChapterDetectorVersion(id: Long, version: Int) {
        val prefs = app.getSharedPreferences(CHAPTER_SCAN_PREFS, Context.MODE_PRIVATE)
        prefs.edit().putInt("comic_$id", version).apply()
    }

    fun toggleChapterStartAtCurrentPage() {
        val total = totalPageCount()
        val page = _currentPage.value
        if (total <= 1 || page !in 1 until total) return
        viewModelScope.launch {
            comicRepository.toggleChapterStartAtPage(comicId, page, total)
        }
    }

    override fun onCleared() {
        loadPageJob?.cancel()
        webtoonPersistPageJob?.cancel()
        chapterScanJob?.cancel()
        pageCache?.close()
        pageCache = null
        super.onCleared()
    }

    class Factory(
        private val application: Application,
        private val comicId: Long,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return ReaderViewModel(application, comicId) as T
        }
    }

    companion object {
        private const val CHAPTER_SCAN_PREFS = "chapter_scan_versions"
        const val MIN_MAGNIFICATION: Float = 1.4f
        const val MAX_MAGNIFICATION: Float = 3.5f
        const val DEFAULT_MAGNIFICATION: Float = 3.5f
        const val MAX_WEBTOON_SIDE_PADDING: Float = 0.24f
    }
}
