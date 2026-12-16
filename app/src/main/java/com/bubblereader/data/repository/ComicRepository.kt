package com.bubblereader.data.repository

import com.bubblereader.comic.CbrPageSource
import com.bubblereader.comic.ComicPageSource
import com.bubblereader.comic.ComicPageSourceFactory
import com.bubblereader.data.db.BubbleDao
import com.bubblereader.data.db.BubbleEntity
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.io.File
import java.util.Collections

class ComicRepository(
    private val comicDao: ComicDao,
    private val bubbleDao: BubbleDao,
    private val importManager: ComicImportManager,
    private val cacheDir: File
) {

    private val inFlightSortUpgrades: MutableSet<Long> =
        Collections.synchronizedSet(HashSet())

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
            comicDao.updateCompletedForComics(comicIds, isCompleted)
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
            val existing = bubbleDao.getBubblesForComic(comicId)
            if (existing.isEmpty()) {
                comicDao.updateBubbleSortVersion(comicId, BubbleSorter.CURRENT_SORT_VERSION)
                return@withContext
            }

            val comic = comicDao.getComicById(comicId)
            val source = openPageSourceOrNull(comic)
            try {
                val pages = existing.groupBy { it.pageIndex }.entries.sortedBy { it.key }
                val resorted = ArrayList<BubbleEntity>()
                for ((pageIndex, pageBubbles) in pages) {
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
                bubbleDao.replaceAllBubblesForComic(comicId, resorted)
                comicDao.updateBubbleSortVersion(comicId, BubbleSorter.CURRENT_SORT_VERSION)
            } finally {
                runCatching { source?.close() }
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
                val freshComic = comicDao.getComicById(comic.id) ?: return@withContext
                if (freshComic.processingStatus != ProcessingStatus.READY ||
                    freshComic.bubbleSortVersion >= BubbleSorter.CURRENT_SORT_VERSION
                ) {
                    return@withContext
                }

                val existing = bubbleDao.getBubblesForComic(comic.id)
                if (existing.isEmpty()) {
                    comicDao.updateBubbleSortVersion(comic.id, BubbleSorter.CURRENT_SORT_VERSION)
                    return@withContext
                }

                val pagesToSort = existing
                    .groupBy { it.pageIndex }
                    .entries
                    .filter { it.value.size >= 2 }
                    .sortedWith(
                        compareBy<Map.Entry<Int, List<BubbleEntity>>> {
                            if (it.key == priorityPage) 0 else 1
                        }.thenBy { it.key }
                    )

                val source = openPageSourceOrNull(freshComic)
                try {
                    for ((pageIdx, rawPageBubbles) in pagesToSort) {
                        yield()
                        val latestComic = comicDao.getComicById(comic.id) ?: return@withContext
                        if (latestComic.processingStatus != ProcessingStatus.READY) {
                            return@withContext
                        }
                        val currentDirection = latestComic.readingDirection
                        val currentOrder = rawPageBubbles.sortedBy { it.orderIndex }
                        val detected = currentOrder.map { it.toDetectedBubble() }
                        val panels = if (source != null) {
                            detectPanelsForPage(source, pageIdx, currentDirection, detected)
                        } else {
                            emptyList()
                        }
                        val sorted = BubbleSorter.sort(detected, currentDirection, panels)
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
                            bubbleDao.replaceBubblesForPage(comic.id, pageIdx, updatedEntities)
                        }
                    }
                    comicDao.updateBubbleSortVersion(comic.id, BubbleSorter.CURRENT_SORT_VERSION)
                } finally {
                    runCatching { source?.close() }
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

    companion object {
        private const val PANEL_ANALYSIS_MAX_DIMENSION = 1024
    }
}
