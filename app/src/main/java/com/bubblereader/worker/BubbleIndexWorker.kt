package com.bubblereader.worker

import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.room.withTransaction
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.bubblereader.comic.ComicPageSourceFactory
import com.bubblereader.data.db.BubbleDao
import com.bubblereader.data.db.BubbleEntity
import com.bubblereader.data.db.BubbleReaderDatabase
import com.bubblereader.data.db.ComicDao
import com.bubblereader.data.db.ComicEntity
import com.bubblereader.data.model.ProcessingStatus
import com.bubblereader.data.repository.ModelRepository
import com.bubblereader.detection.BubbleDetector
import com.bubblereader.detection.BubbleDetectorManager
import com.bubblereader.detection.BubbleSorter
import com.bubblereader.detection.ComicPanelDetector
import com.bubblereader.detection.PanelNode
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

class BubbleIndexWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

    private enum class SingleComicOutcome {
        COMPLETED_OR_SKIPPED,
        STOPPED_BY_WORK_MANAGER,
    }

    override suspend fun doWork(): Result = withContext(queueDispatcher) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
        queueMutex.withLock {
            val db = BubbleReaderDatabase.getInstance(applicationContext)
            val comicDao = db.comicDao()
            val bubbleDao = db.bubbleDao()
            val modelRepository = ModelRepository(applicationContext)
            val detectorManager = BubbleDetectorManager(applicationContext, modelRepository)

            var activeDetector: BubbleDetector? = null
            var activeSignature: String? = null

            try {
                while (!isStopped) {
                    val nextComic = comicDao.getNextPendingComic() ?: break
                    val currentSignature = modelRepository.activeModelSignature()
                    if (activeDetector == null || activeSignature != currentSignature) {
                        runCatching { activeDetector?.close() }
                        activeDetector = detectorManager.createActiveDetector()
                        activeSignature = currentSignature
                        Log.i(TAG, "Initialized queue detector: ${activeDetector.engineName}")
                    }

                    var detectorThrew = false
                    val outcome = processSingleComic(
                        db = db,
                        comicDao = comicDao,
                        bubbleDao = bubbleDao,
                        comic = nextComic,
                        detector = activeDetector,
                        onDetectorError = { detectorThrew = true },
                    )
                    if (detectorThrew) {
                        runCatching { activeDetector.close() }
                        activeDetector = null
                        activeSignature = null
                    }
                    if (outcome == SingleComicOutcome.STOPPED_BY_WORK_MANAGER || isStopped) {
                        return@withLock Result.retry()
                    }
                    yield()
                    delay(INTER_COMIC_PACING_MS)
                }
                Result.success()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.e(TAG, "Queue worker interrupted unexpectedly", t)
                Result.retry()
            } finally {
                currentlyProcessingComicId.set(-1L)
                requestedAbortComicId.set(-1L)
                runCatching { activeDetector?.close() }
            }
        }
    }

    private suspend fun processSingleComic(
        db: BubbleReaderDatabase,
        comicDao: ComicDao,
        bubbleDao: BubbleDao,
        comic: ComicEntity,
        detector: BubbleDetector,
        onDetectorError: () -> Unit,
    ): SingleComicOutcome {
        val comicId = comic.id
        val comicFile = File(comic.localFilePath)
        if (!comicFile.exists()) {
            db.withTransaction {
                if (comicDao.getComicById(comicId) != null) {
                    comicDao.updateProgress(
                        comicId = comicId,
                        status = ProcessingStatus.FAILED,
                        processedPages = 0,
                        estimatedSecondsRemaining = 0,
                    )
                }
            }
            return SingleComicOutcome.COMPLETED_OR_SKIPPED
        }

        currentlyProcessingComicId.set(comicId)
        requestedAbortComicId.compareAndSet(comicId, -1L)
        var processedCount = 0

        try {
            val claimed = db.withTransaction {
                val fresh = comicDao.getComicById(comicId) ?: return@withTransaction false
                if (fresh.processingStatus != ProcessingStatus.PROCESSING &&
                    fresh.processingStatus != ProcessingStatus.QUEUED
                ) {
                    return@withTransaction false
                }
                bubbleDao.deleteBubblesForComic(comicId)
                comicDao.updateProgress(
                    comicId = comicId,
                    status = ProcessingStatus.PROCESSING,
                    processedPages = 0,
                    estimatedSecondsRemaining = fresh.pageCount.coerceAtLeast(1) * 2,
                )
                true
            }
            if (!claimed) {
                return SingleComicOutcome.COMPLETED_OR_SKIPPED
            }

            Log.i(TAG, "Indexing comic $comicId (${comic.title}) via ${detector.engineName}")

            ComicPageSourceFactory.open(comicFile, comic.format, applicationContext.cacheDir).use { source ->
                val totalPages = source.pageCount.coerceAtLeast(comic.pageCount)
                var emaMsPerPage = 0.0

                for (pageIndex in 0 until totalPages) {
                    if (isStopped) {
                        return SingleComicOutcome.STOPPED_BY_WORK_MANAGER
                    }
                    if (requestedAbortComicId.get() == comicId) {
                        return SingleComicOutcome.COMPLETED_OR_SKIPPED
                    }

                    val pageStartMs = SystemClock.elapsedRealtime()
                    val pageBitmap = source.decodePage(pageIndex, DETECTION_MAX_DIMENSION)
                    var panelTree: PanelNode? = null
                    val detections = if (pageBitmap != null) {
                        try {
                            val detected = detector.detect(pageBitmap)
                            if (detected.size >= 2) {
                                panelTree = runCatching {
                                    ComicPanelDetector.detectPanelTree(pageBitmap, detected)
                                }.getOrNull()
                            }
                            detected
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            onDetectorError()
                            throw t
                        } finally {
                            if (!pageBitmap.isRecycled) {
                                pageBitmap.recycle()
                            }
                        }
                    } else {
                        emptyList()
                    }

                    val elapsedMs = (SystemClock.elapsedRealtime() - pageStartMs).coerceAtLeast(1L)
                    emaMsPerPage = if (pageIndex == 0) {
                        elapsedMs.toDouble()
                    } else {
                        EMA_ALPHA * elapsedMs.toDouble() + (1.0 - EMA_ALPHA) * emaMsPerPage
                    }

                    processedCount = pageIndex + 1
                    val remainingPages = (totalPages - processedCount).coerceAtLeast(0)
                    val etaSeconds = ((remainingPages * emaMsPerPage) / 1000.0)
                        .roundToInt()
                        .coerceAtLeast(if (remainingPages > 0) 1 else 0)

                    val stillActive = db.withTransaction {
                        val currentComic = comicDao.getComicById(comicId)
                        if (currentComic == null ||
                            currentComic.processingStatus != ProcessingStatus.PROCESSING ||
                            requestedAbortComicId.get() == comicId
                        ) {
                            return@withTransaction false
                        }
                        val readingOrder = panelTree?.toReadingOrder(currentComic.readingDirection)
                            ?: emptyList()
                        val entities = BubbleSorter.sort(
                            detections,
                            currentComic.readingDirection,
                            readingOrder,
                        ).map { item ->
                            BubbleEntity(
                                comicId = comicId,
                                pageIndex = pageIndex,
                                orderIndex = item.orderIndex,
                                normLeft = item.bubble.normLeft,
                                normTop = item.bubble.normTop,
                                normRight = item.bubble.normRight,
                                normBottom = item.bubble.normBottom,
                                confidence = item.bubble.confidence,
                            )
                        }
                        bubbleDao.replaceBubblesForPage(comicId, pageIndex, entities)
                        comicDao.updateProgress(
                            comicId = comicId,
                            status = ProcessingStatus.PROCESSING,
                            processedPages = processedCount,
                            estimatedSecondsRemaining = etaSeconds,
                        )
                        true
                    }
                    if (!stillActive) {
                        return SingleComicOutcome.COMPLETED_OR_SKIPPED
                    }

                    yield()
                    delay(INTER_PAGE_PACING_MS)
                }

                db.withTransaction {
                    val currentComic = comicDao.getComicById(comicId)
                    if (currentComic != null &&
                        currentComic.processingStatus == ProcessingStatus.PROCESSING &&
                        requestedAbortComicId.get() != comicId
                    ) {
                        comicDao.updateProgress(
                            comicId = comicId,
                            status = ProcessingStatus.READY,
                            processedPages = totalPages,
                            estimatedSecondsRemaining = 0,
                        )
                        comicDao.updateBubbleSortVersion(comicId, BubbleSorter.CURRENT_SORT_VERSION)
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.e(TAG, "Failed indexing comic $comicId", t)
            db.withTransaction {
                val currentComic = comicDao.getComicById(comicId)
                if (currentComic != null && currentComic.processingStatus == ProcessingStatus.PROCESSING) {
                    comicDao.updateProgress(
                        comicId = comicId,
                        status = ProcessingStatus.FAILED,
                        processedPages = processedCount,
                        estimatedSecondsRemaining = 0,
                    )
                }
            }
        } finally {
            currentlyProcessingComicId.compareAndSet(comicId, -1L)
            requestedAbortComicId.compareAndSet(comicId, -1L)
        }

        return SingleComicOutcome.COMPLETED_OR_SKIPPED
    }

    companion object {
        const val QUEUE_WORK_NAME = "bubble_index_queue"
        const val WORK_TAG_QUEUE = "bubble_index_queue_tag"
        private const val TAG = "BubbleIndexWorker"
        private const val DETECTION_MAX_DIMENSION = 1280
        private const val EMA_ALPHA = 0.35
        private const val INTER_PAGE_PACING_MS = 20L
        private const val INTER_COMIC_PACING_MS = 150L

        private val queueMutex = Mutex()
        private val currentlyProcessingComicId = AtomicLong(-1L)
        private val requestedAbortComicId = AtomicLong(-1L)
        private val queueDispatcher: ExecutorCoroutineDispatcher = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "BubbleIndexQueue").apply {
                priority = Thread.MIN_PRIORITY
                isDaemon = true
            }
        }.asCoroutineDispatcher()

        fun requestAbortComic(comicId: Long) {
            if (currentlyProcessingComicId.get() == comicId) {
                requestedAbortComicId.set(comicId)
            }
        }
    }
}
