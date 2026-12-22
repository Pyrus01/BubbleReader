package com.bubblereader.data.repository

import androidx.room.withTransaction
import com.bubblereader.comic.CbrPageSource
import com.bubblereader.comic.ComicPageSource
import com.bubblereader.comic.ComicPageSourceFactory
import com.bubblereader.data.db.BubbleDao
import com.bubblereader.data.db.BubbleEntity
import com.bubblereader.data.db.BubbleReaderDatabase
import com.bubblereader.data.db.ChapterDao
import com.bubblereader.data.db.ChapterEntity
import com.bubblereader.data.db.ComicDao
import com.bubblereader.data.db.ComicEntity
import com.bubblereader.data.model.ProcessingStatus
import com.bubblereader.data.model.ReadingDirection
import com.bubblereader.data.model.ReadingMode
import com.bubblereader.detection.BubbleSorter
import com.bubblereader.detection.ChapterDetector
import com.bubblereader.detection.ComicPanel
import com.bubblereader.detection.ComicPanelDetector
import com.bubblereader.detection.DetectedBubble
import com.bubblereader.worker.ComicImportManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

class ComicRepository(
    private val comicDao: ComicDao,
    private val bubbleDao: BubbleDao,
    private val importManager: ComicImportManager,
    private val cacheDir: File,
    private val database: BubbleReaderDatabase? = null,
    private val chapterDao: ChapterDao? = database?.chapterDao(),
) {

    private val inFlightSortUpgrades: MutableSet<Long> =
        Collections.synchronizedSet(HashSet())

    private val comicLocks = ConcurrentHashMap<Long, Mutex>()
    private val chapterScanLocks = ConcurrentHashMap<Long, Mutex>()

    private fun lockFor(comicId: Long): Mutex = comicLocks.computeIfAbsent(comicId) { Mutex() }
    private fun chapterScanLockFor(comicId: Long): Mutex = chapterScanLocks.computeIfAbsent(comicId) { Mutex() }

    private suspend fun <T> runInTransaction(block: suspend () -> T): T =
        if (database != null) database.withTransaction(block) else block()

    fun observeAllComics(): Flow<List<ComicEntity>> = comicDao.observeAllComics()

    fun observeComic(comicId: Long): Flow<ComicEntity?> = comicDao.observeComic(comicId)

    fun observeBubblesForComic(comicId: Long): Flow<List<BubbleEntity>> =
        bubbleDao.observeBubblesForComic(comicId)

    fun observeChaptersForComic(comicId: Long): Flow<List<ChapterEntity>> =
        chapterDao?.observeChaptersForComic(comicId) ?: flowOf(emptyList())

    suspend fun updateLastReadPage(comicId: Long, pageIndex: Int) {
        withContext(Dispatchers.IO) {
            comicDao.updateLastReadPage(comicId, pageIndex)
        }
    }

    suspend fun setComicCompleted(
        comicId: Long,
        isCompleted: Boolean,
        resetPageIfUnread: Boolean = false
    ) {
        withContext(Dispatchers.IO) {
            if (!isCompleted && resetPageIfUnread) {
                comicDao.updateCompletedAndPage(comicId, false, 0)
            } else {
                comicDao.updateCompleted(comicId, isCompleted)
            }
        }
    }

    suspend fun setComicsCompleted(comicIds: List<Long>, isCompleted: Boolean) {
        if (comicIds.isEmpty()) return
        withContext(Dispatchers.IO) {
            runInTransaction {
                comicIds.distinct().chunked(SQLITE_MAX_BIND_ARGS).forEach { chunk ->
                    if (isCompleted) {
                        comicDao.updateCompletedForComics(chunk, true)
                    } else {
                        comicDao.markComicsUnreadAndResetFinishedPages(chunk)
                    }
                }
            }
        }
    }

    suspend fun updateReadingMode(comicId: Long, newMode: ReadingMode) {
        withContext(Dispatchers.IO) {
            comicDao.updateReadingMode(comicId, newMode)
        }
    }

    suspend fun updateReadingDirectionAndResort(comicId: Long, newDirection: ReadingDirection) {
        withContext(Dispatchers.IO) {
            comicDao.updateReadingDirection(comicId, newDirection)

            lockFor(comicId).withLock {
                val comic = comicDao.getComicById(comicId) ?: return@withLock
                if (comic.readingDirection != newDirection) {
                    return@withLock
                }

                val existing = bubbleDao.getBubblesForComic(comicId)
                val isIndexingActive = comic.processingStatus == ProcessingStatus.PROCESSING ||
                    comic.processingStatus == ProcessingStatus.QUEUED
                val source = openPageSourceOrNull(comic)
                try {
                    if (existing.isEmpty()) {
                        if (source != null && comic.processingStatus == ProcessingStatus.READY) {
                            runInTransaction {
                                val latest = comicDao.getComicById(comicId)
                                if (latest != null &&
                                    latest.readingDirection == newDirection &&
                                    latest.processingStatus == ProcessingStatus.READY
                                ) {
                                    comicDao.updateBubbleSortVersion(
                                        comicId,
                                        BubbleSorter.CURRENT_SORT_VERSION
                                    )
                                }
                            }
                        }
                        return@withLock
                    }

                    val pages = existing.groupBy { it.pageIndex }.entries.sortedBy { it.key }
                    if (isIndexingActive) {
                        for ((pageIndex, pageBubbles) in pages) {
                            currentCoroutineContext().ensureActive()
                            val preCheck = comicDao.getComicById(comicId) ?: return@withLock
                            if (preCheck.readingDirection != newDirection) {
                                return@withLock
                            }
                            val detected = pageBubbles.map { it.toDetectedBubble() }
                            val panels = if (detected.size >= 2 && source != null) {
                                detectPanelsForPage(source, pageIndex, newDirection, detected)
                            } else {
                                emptyList()
                            }
                            val sorted = BubbleSorter.sort(detected, newDirection, panels)
                            val updatedPage = sorted.map { sb ->
                                BubbleEntity(
                                    comicId = comicId,
                                    pageIndex = pageIndex,
                                    orderIndex = sb.orderIndex,
                                    normLeft = sb.bubble.normLeft,
                                    normTop = sb.bubble.normTop,
                                    normRight = sb.bubble.normRight,
                                    normBottom = sb.bubble.normBottom,
                                    confidence = sb.bubble.confidence
                                )
                            }
                            val committed = runInTransaction {
                                val latest = comicDao.getComicById(comicId)
                                if (latest != null && latest.readingDirection == newDirection) {
                                    bubbleDao.replaceBubblesForPage(comicId, pageIndex, updatedPage)
                                    true
                                } else {
                                    false
                                }
                            }
                            if (!committed) {
                                return@withLock
                            }
                        }
                        return@withLock
                    }

                    val resorted = ArrayList<BubbleEntity>(existing.size)
                    for ((pageIndex, pageBubbles) in pages) {
                        currentCoroutineContext().ensureActive()
                        val preCheck = comicDao.getComicById(comicId) ?: return@withLock
                        if (preCheck.readingDirection != newDirection ||
                            preCheck.processingStatus == ProcessingStatus.PROCESSING ||
                            preCheck.processingStatus == ProcessingStatus.QUEUED
                        ) {
                            return@withLock
                        }
                        val detected = pageBubbles.map { it.toDetectedBubble() }
                        val panels = if (detected.size >= 2 && source != null) {
                            detectPanelsForPage(source, pageIndex, newDirection, detected)
                        } else {
                            emptyList()
                        }
                        val sorted = BubbleSorter.sort(detected, newDirection, panels)
                        resorted.addAll(
                            sorted.map { sb ->
                                BubbleEntity(
                                    comicId = comicId,
                                    pageIndex = pageIndex,
                                    orderIndex = sb.orderIndex,
                                    normLeft = sb.bubble.normLeft,
                                    normTop = sb.bubble.normTop,
                                    normRight = sb.bubble.normRight,
                                    normBottom = sb.bubble.normBottom,
                                    confidence = sb.bubble.confidence
                                )
                            }
                        )
                    }

                    runInTransaction {
                        val latest = comicDao.getComicById(comicId)
                        if (latest != null &&
                            latest.readingDirection == newDirection &&
                            latest.processingStatus != ProcessingStatus.PROCESSING &&
                            latest.processingStatus != ProcessingStatus.QUEUED
                        ) {
                            bubbleDao.replaceAllBubblesForComic(comicId, resorted)
                            if (source != null && latest.processingStatus == ProcessingStatus.READY) {
                                comicDao.updateBubbleSortVersion(
                                    comicId,
                                    BubbleSorter.CURRENT_SORT_VERSION
                                )
                            }
                        }
                    }
                } finally {
                    runCatching { source?.close() }
                }
            }
        }
    }

    suspend fun upgradeBubbleOrderingIfNeeded(comic: ComicEntity, priorityPage: Int = 0) {
        if (comic.processingStatus != ProcessingStatus.READY ||
            comic.bubbleSortVersion >= BubbleSorter.CURRENT_SORT_VERSION
        ) {
            return
        }
        if (!inFlightSortUpgrades.add(comic.id)) {
            return
        }
        try {
            withContext(Dispatchers.IO) {
                lockFor(comic.id).withLock {
                    val freshComic = comicDao.getComicById(comic.id) ?: return@withLock
                    if (freshComic.processingStatus != ProcessingStatus.READY ||
                        freshComic.bubbleSortVersion >= BubbleSorter.CURRENT_SORT_VERSION
                    ) {
                        return@withLock
                    }

                    val initialDirection = freshComic.readingDirection
                    val source = openPageSourceOrNull(freshComic) ?: return@withLock
                    try {
                        val existing = bubbleDao.getBubblesForComic(comic.id)
                        if (existing.isNotEmpty()) {
                            val pagesToSort = existing
                                .groupBy { it.pageIndex }
                                .entries
                                .filter { it.value.size >= 2 }
                                .sortedWith(
                                    compareBy<Map.Entry<Int, List<BubbleEntity>>> {
                                        if (it.key == priorityPage) 0 else 1
                                    }.thenBy { it.key }
                                )

                            for ((pageIdx, rawPageBubbles) in pagesToSort) {
                                currentCoroutineContext().ensureActive()
                                yield()
                                val preCheck = comicDao.getComicById(comic.id) ?: return@withLock
                                if (preCheck.processingStatus != ProcessingStatus.READY ||
                                    preCheck.bubbleSortVersion >= BubbleSorter.CURRENT_SORT_VERSION ||
                                    preCheck.readingDirection != initialDirection
                                ) {
                                    return@withLock
                                }

                                val currentOrder = rawPageBubbles.sortedBy { it.orderIndex }
                                val detected = currentOrder.map { it.toDetectedBubble() }
                                val panels = detectPanelsForPage(
                                    source,
                                    pageIdx,
                                    initialDirection,
                                    detected
                                )
                                val sorted = BubbleSorter.sort(detected, initialDirection, panels)
                                val orderChanged = currentOrder.size == sorted.size &&
                                    currentOrder.indices.any { idx ->
                                        val existingBubble = currentOrder[idx]
                                        val sortedBubble = sorted[idx].bubble
                                        existingBubble.normLeft != sortedBubble.normLeft ||
                                            existingBubble.normTop != sortedBubble.normTop ||
                                            existingBubble.normRight != sortedBubble.normRight ||
                                            existingBubble.normBottom != sortedBubble.normBottom
                                    }
                                if (orderChanged) {
                                    val updatedEntities = sorted.map { sb ->
                                        BubbleEntity(
                                            comicId = comic.id,
                                            pageIndex = pageIdx,
                                            orderIndex = sb.orderIndex,
                                            normLeft = sb.bubble.normLeft,
                                            normTop = sb.bubble.normTop,
                                            normRight = sb.bubble.normRight,
                                            normBottom = sb.bubble.normBottom,
                                            confidence = sb.bubble.confidence
                                        )
                                    }
                                    val committed = runInTransaction {
                                        val latestComic = comicDao.getComicById(comic.id)
                                        if (latestComic != null &&
                                            latestComic.processingStatus == ProcessingStatus.READY &&
                                            latestComic.bubbleSortVersion < BubbleSorter.CURRENT_SORT_VERSION &&
                                            latestComic.readingDirection == initialDirection
                                        ) {
                                            bubbleDao.replaceBubblesForPage(
                                                comic.id,
                                                pageIdx,
                                                updatedEntities
                                            )
                                            true
                                        } else {
                                            false
                                        }
                                    }
                                    if (!committed) {
                                        return@withLock
                                    }
                                }
                            }
                        }

                        runInTransaction {
                            val latestComic = comicDao.getComicById(comic.id)
                            if (latestComic != null &&
                                latestComic.processingStatus == ProcessingStatus.READY &&
                                latestComic.bubbleSortVersion < BubbleSorter.CURRENT_SORT_VERSION &&
                                latestComic.readingDirection == initialDirection
                            ) {
                                comicDao.updateBubbleSortVersion(
                                    comic.id,
                                    BubbleSorter.CURRENT_SORT_VERSION
                                )
                            }
                        }
                    } finally {
                        runCatching { source.close() }
                    }
                }
            }
        } finally {
            inFlightSortUpgrades.remove(comic.id)
        }
    }

    suspend fun scanChaptersForComic(
        comicId: Long,
        onProgress: ((scanned: Int, total: Int) -> Unit)? = null,
    ): Result<List<ChapterEntity>> = withContext(Dispatchers.IO) {
        val dao = chapterDao ?: return@withContext Result.success(emptyList())
        chapterScanLockFor(comicId).withLock {
            try {
                val comic = comicDao.getComicById(comicId)
                    ?: return@withLock Result.success(emptyList())
                val source = openPageSourceOrNull(comic)
                    ?: return@withLock Result.failure(IllegalStateException("Unable to open comic file"))

                val detected = try {
                    val existingBubbles = bubbleDao.getBubblesForComic(comicId)
                    val bubbleCounts = existingBubbles.groupingBy { it.pageIndex }.eachCount()
                    ChapterDetector.detect(
                        pageSource = source,
                        comicTitle = comic.title,
                        bubbleCountsByPage = bubbleCounts,
                        onProgress = onProgress,
                    )
                } finally {
                    runCatching { source.close() }
                }

                val entities = detected.map { it.toEntity(comicId) }
                val saved = runInTransaction {
                    if (comicDao.getComicById(comicId) == null) {
                        return@runInTransaction emptyList()
                    }
                    dao.replaceChaptersForComic(comicId, entities)
                    comicDao.updateChaptersScanned(comicId, true)
                    entities
                }
                Result.success(saved)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }
    }

    suspend fun toggleChapterStartAtPage(
        comicId: Long,
        pageIndex: Int,
        totalPages: Int,
        customTitle: String? = null,
    ) = withContext(Dispatchers.IO) {
        val dao = chapterDao ?: return@withContext
        if (totalPages <= 1 || pageIndex !in 1 until totalPages) return@withContext
        chapterScanLockFor(comicId).withLock {
            runInTransaction {
                if (comicDao.getComicById(comicId) == null) return@runInTransaction
                val current = dao.getChaptersForComic(comicId)
                val existingStarts = if (current.isEmpty()) {
                    linkedMapOf(0 to "Chapter 1")
                } else {
                    LinkedHashMap<Int, String>().apply {
                        for (c in current) {
                            put(c.startPage.coerceIn(0, totalPages - 1), c.title)
                        }
                        if (!containsKey(0)) {
                            put(0, "Chapter 1")
                        }
                    }
                }

                if (existingStarts.containsKey(pageIndex)) {
                    existingStarts.remove(pageIndex)
                } else {
                    existingStarts[pageIndex] = customTitle?.trim().orEmpty()
                }

                val sortedStarts = existingStarts.entries.sortedBy { it.key }
                if (sortedStarts.size < 2) {
                    dao.deleteChaptersForComic(comicId)
                } else {
                    var autoNum = 1
                    val updated = sortedStarts.mapIndexed { idx, (start, title) ->
                        val end = if (idx + 1 < sortedStarts.size) {
                            (sortedStarts[idx + 1].key - 1).coerceAtLeast(start)
                        } else {
                            totalPages - 1
                        }
                        val resolvedTitle = title.ifBlank { "Chapter $autoNum" }
                        autoNum++
                        ChapterEntity(
                            comicId = comicId,
                            chapterIndex = idx,
                            title = resolvedTitle,
                            startPage = start,
                            endPage = end,
                            source = ChapterEntity.SOURCE_MANUAL,
                        )
                    }
                    dao.replaceChaptersForComic(comicId, updated)
                }
                comicDao.updateChaptersScanned(comicId, true)
            }
        }
    }

    private fun openPageSourceOrNull(comic: ComicEntity?): ComicPageSource? {
        if (comic == null || comic.localFilePath.isBlank()) {
            return null
        }
        val file = File(comic.localFilePath)
        if (!file.exists()) {
            return null
        }
        return runCatching {
            ComicPageSourceFactory.open(file, comic.format, cacheDir)
        }.getOrNull()
    }

    private fun detectPanelsForPage(
        source: ComicPageSource,
        pageIndex: Int,
        direction: ReadingDirection,
        bubbles: List<DetectedBubble>
    ): List<ComicPanel> {
        val bitmap = runCatching {
            source.decodePage(pageIndex, PANEL_ANALYSIS_MAX_DIMENSION)
        }.getOrNull() ?: return emptyList()
        return try {
            runCatching {
                ComicPanelDetector.detectPanels(bitmap, direction, bubbles)
            }.getOrDefault(emptyList())
        } finally {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    private fun BubbleEntity.toDetectedBubble(): DetectedBubble {
        return DetectedBubble(
            normLeft = normLeft,
            normTop = normTop,
            normRight = normRight,
            normBottom = normBottom,
            confidence = confidence
        )
    }

    suspend fun reindexComic(comicId: Long) {
        importManager.enqueueReindex(comicId)
    }

    suspend fun deleteComic(comic: ComicEntity) {
        withContext(Dispatchers.IO) {
            importManager.cancelWork(comic.id)
            lockFor(comic.id).withLock {
                comicDao.deleteComicById(comic.id)
                if (comic.localFilePath.isNotBlank()) {
                    val comicFile = File(comic.localFilePath)
                    runCatching { CbrPageSource.clearCacheForFile(cacheDir, comicFile) }
                    runCatching { comicFile.delete() }
                }
                if (comic.coverImagePath.isNotBlank()) {
                    runCatching { File(comic.coverImagePath).delete() }
                }
            }
        }
    }

    companion object {
        private const val PANEL_ANALYSIS_MAX_DIMENSION = 1024
        private const val SQLITE_MAX_BIND_ARGS = 900
    }
}
