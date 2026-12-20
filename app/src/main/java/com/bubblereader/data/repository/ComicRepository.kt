package com.bubblereader.data.repository

import androidx.room.withTransaction
import com.bubblereader.comic.CbrPageSource
import com.bubblereader.comic.ComicPageSource
import com.bubblereader.comic.ComicPageSourceFactory
import com.bubblereader.data.db.BubbleDao
import com.bubblereader.data.db.BubbleEntity
import com.bubblereader.data.db.BubbleReaderDatabase
import com.bubblereader.data.db.ComicDao
import com.bubblereader.data.db.ComicEntity
import com.bubblereader.data.model.ProcessingStatus
import com.bubblereader.data.model.ReadingDirection
import com.bubblereader.data.model.ReadingMode
import com.bubblereader.detection.BubbleSorter
import com.bubblereader.detection.ComicPanel
import com.bubblereader.detection.ComicPanelDetector
import com.bubblereader.detection.DetectedBubble
import com.bubblereader.worker.ComicImportManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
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
    private val database: BubbleReaderDatabase? = null
) {

    private val inFlightSortUpgrades: MutableSet<Long> =
        Collections.synchronizedSet(HashSet())

    private val comicLocks = ConcurrentHashMap<Long, Mutex>()

    private fun lockFor(comicId: Long): Mutex = comicLocks.computeIfAbsent(comicId) { Mutex() }

    private suspend fun <T> runInTransaction(block: suspend () -> T): T =
        if (database != null) database.withTransaction(block) else block()

    fun observeAllComics(): Flow<List<ComicEntity>> = comicDao.observeAllComics()

    fun observeComic(comicId: Long): Flow<ComicEntity?> = comicDao.observeComic(comicId)

    fun observeBubblesForComic(comicId: Long): Flow<List<BubbleEntity>> =
        bubbleDao.observeBubblesForComic(comicId)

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
