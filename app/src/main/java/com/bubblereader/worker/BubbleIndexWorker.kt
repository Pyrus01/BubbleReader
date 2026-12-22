package com.bubblereader.worker

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.room.withTransaction
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.bubblereader.BubbleReaderApplication
import com.bubblereader.MainActivity
import com.bubblereader.R
import com.bubblereader.comic.CbrPageSource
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
import com.bubblereader.detection.ChapterDetector
import com.bubblereader.detection.ComicPanelDetector
import com.bubblereader.detection.DetectedBubble
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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

    private data class DecodedPage(
        val pageIndex: Int,
        val bitmap: Bitmap?,
    )

    private data class DetectedPage(
        val pageIndex: Int,
        val bitmap: Bitmap?,
        val detections: List<DetectedBubble>,
    )

    override suspend fun doWork(): Result = withContext(queueDispatcher) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_LESS_FAVORABLE) }
        ensureNotificationChannel()
        queueMutex.withLock {
            val db = BubbleReaderDatabase.getInstance(applicationContext)
            val comicDao = db.comicDao()
            val bubbleDao = db.bubbleDao()
            val modelRepository = (applicationContext as? BubbleReaderApplication)?.modelRepository
                ?: ModelRepository(applicationContext)
            val detectorManager = BubbleDetectorManager(applicationContext, modelRepository)

            var activeDetector: BubbleDetector? = null
            var activeSignature: String? = null
            var foregroundPromoted = false

            try {
                while (!isStopped) {
                    val nextComic = comicDao.getNextPendingComic() ?: break
                    if (!foregroundPromoted) {
                        foregroundPromoted = promoteToForeground(
                            title = nextComic.title,
                            processed = nextComic.processedPages.coerceAtLeast(0),
                            total = nextComic.pageCount.coerceAtLeast(0),
                            etaSeconds = nextComic.estimatedSecondsRemaining.coerceAtLeast(0),
                        )
                    } else {
                        updateProgressNotification(
                            title = nextComic.title,
                            processed = nextComic.processedPages.coerceAtLeast(0),
                            total = nextComic.pageCount.coerceAtLeast(0),
                            etaSeconds = nextComic.estimatedSecondsRemaining.coerceAtLeast(0),
                        )
                    }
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
                if (!foregroundPromoted) {
                    cancelProgressNotification()
                }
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
            runCatching { CbrPageSource.clearCacheForFile(applicationContext.cacheDir, comicFile) }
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

        // Capture cache directory while comicFile still exists (length/lastModified are part of the key).
        val expectedCbrCacheDir = CbrPageSource.cacheDirFor(applicationContext.cacheDir, comicFile)

        currentlyProcessingComicId.set(comicId)
        requestedAbortComicId.compareAndSet(comicId, -1L)
        var processedCount = 0

        try {
            // Claim comic; if it was interrupted mid-volume while PROCESSING, resume from processedPages.
            val startPage = db.withTransaction {
                val fresh = comicDao.getComicById(comicId) ?: return@withTransaction -1
                if (fresh.processingStatus != ProcessingStatus.PROCESSING &&
                    fresh.processingStatus != ProcessingStatus.QUEUED
                ) {
                    return@withTransaction -1
                }
                val isResuming = fresh.processingStatus == ProcessingStatus.PROCESSING &&
                    fresh.processedPages > 0
                if (isResuming) {
                    fresh.processedPages
                } else {
                    bubbleDao.deleteBubblesForComic(comicId)
                    comicDao.updateProgress(
                        comicId = comicId,
                        status = ProcessingStatus.PROCESSING,
                        processedPages = 0,
                        estimatedSecondsRemaining = fresh.pageCount.coerceAtLeast(1) * 2,
                    )
                    0
                }
            }
            if (startPage < 0) {
                return SingleComicOutcome.COMPLETED_OR_SKIPPED
            }
            processedCount = startPage

            if (startPage > 0) {
                Log.i(TAG, "Resuming comic $comicId (${comic.title}) from page $startPage via ${detector.engineName}")
            } else {
                Log.i(TAG, "Indexing comic $comicId (${comic.title}) via ${detector.engineName}")
            }

            ComicPageSourceFactory.open(comicFile, comic.format, applicationContext.cacheDir).use { source ->
                val totalPages = source.pageCount
                if (totalPages <= 0) {
                    db.withTransaction {
                        val currentComic = comicDao.getComicById(comicId)
                        if (currentComic != null && currentComic.processingStatus == ProcessingStatus.PROCESSING) {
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
                val clampedStartPage = startPage.coerceIn(0, totalPages)
                var stoppedByWorkManager = false
                var abortedOrInactive = false

                if (clampedStartPage < totalPages) {
                    updateProgressNotification(
                        title = comic.title,
                        processed = clampedStartPage,
                        total = totalPages,
                        etaSeconds = (totalPages - clampedStartPage) * 2,
                    )

                    val pipelineAborted = AtomicBoolean(false)
                    val decodedChannel = Channel<DecodedPage>(
                        capacity = PIPELINE_BUFFER_CAPACITY,
                        onUndeliveredElement = { recycleQuietly(it.bitmap) },
                    )
                    val detectedChannel = Channel<DetectedPage>(
                        capacity = PIPELINE_BUFFER_CAPACITY,
                        onUndeliveredElement = { recycleQuietly(it.bitmap) },
                    )

                    fun shouldStopPipeline(): Boolean =
                        isStopped || requestedAbortComicId.get() == comicId || pipelineAborted.get()

                    try {
                        coroutineScope {
                            // Stage 1: Decode pages on IO ahead of TFLite inference.
                            val decoderJob = launch(Dispatchers.IO) {
                                try {
                                    for (pageIndex in clampedStartPage until totalPages) {
                                        if (shouldStopPipeline()) break
                                        val bitmap = source.decodePage(pageIndex, DETECTION_MAX_DIMENSION)
                                        if (shouldStopPipeline()) {
                                            recycleQuietly(bitmap)
                                            break
                                        }
                                        decodedChannel.send(DecodedPage(pageIndex, bitmap))
                                    }
                                } finally {
                                    decodedChannel.close()
                                }
                            }

                            // Stage 2: Run TFLite inference on the dedicated worker thread (preserves GPU delegate affinity).
                            val detectorJob = launch(queueDispatcher) {
                                try {
                                    for (decoded in decodedChannel) {
                                        if (shouldStopPipeline()) {
                                            recycleQuietly(decoded.bitmap)
                                            break
                                        }
                                        val detections = if (decoded.bitmap != null) {
                                            try {
                                                detector.detect(decoded.bitmap)
                                            } catch (ce: CancellationException) {
                                                recycleQuietly(decoded.bitmap)
                                                throw ce
                                            } catch (t: Throwable) {
                                                recycleQuietly(decoded.bitmap)
                                                onDetectorError()
                                                throw t
                                            }
                                        } else {
                                            emptyList()
                                        }
                                        if (shouldStopPipeline()) {
                                            recycleQuietly(decoded.bitmap)
                                            break
                                        }
                                        detectedChannel.send(
                                            DetectedPage(
                                                pageIndex = decoded.pageIndex,
                                                bitmap = decoded.bitmap,
                                                detections = detections,
                                            ),
                                        )
                                    }
                                } finally {
                                    decodedChannel.cancel()
                                    detectedChannel.close()
                                }
                            }

                            // Stage 3: Panel segmentation, bubble reading-order sort, and Room persistence on Default.
                            val postProcessJob = launch(Dispatchers.Default) {
                                var emaMsPerPage = 0.0
                                var lastPageDoneMs = SystemClock.elapsedRealtime()
                                var lastNotificationMs = 0L

                                try {
                                    for (detected in detectedChannel) {
                                        try {
                                            if (isStopped) {
                                                stoppedByWorkManager = true
                                                pipelineAborted.set(true)
                                                decodedChannel.cancel()
                                                detectedChannel.cancel()
                                                break
                                            }
                                            if (requestedAbortComicId.get() == comicId) {
                                                abortedOrInactive = true
                                                pipelineAborted.set(true)
                                                decodedChannel.cancel()
                                                detectedChannel.cancel()
                                                break
                                            }

                                            val bitmap = detected.bitmap
                                            val panelTree = if (bitmap != null && !bitmap.isRecycled && detected.detections.size >= 2) {
                                                runCatching {
                                                    ComicPanelDetector.detectPanelTree(bitmap, detected.detections)
                                                }.getOrNull()
                                            } else {
                                                null
                                            }

                                            val nowMs = SystemClock.elapsedRealtime()
                                            val elapsedMs = (nowMs - lastPageDoneMs).coerceAtLeast(1L)
                                            lastPageDoneMs = nowMs
                                            emaMsPerPage = if (emaMsPerPage == 0.0) {
                                                elapsedMs.toDouble()
                                            } else {
                                                EMA_ALPHA * elapsedMs.toDouble() + (1.0 - EMA_ALPHA) * emaMsPerPage
                                            }

                                            val nextProcessedCount = detected.pageIndex + 1
                                            val remainingPages = (totalPages - nextProcessedCount).coerceAtLeast(0)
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
                                                    detected.detections,
                                                    currentComic.readingDirection,
                                                    readingOrder,
                                                ).map { item ->
                                                    BubbleEntity(
                                                        comicId = comicId,
                                                        pageIndex = detected.pageIndex,
                                                        orderIndex = item.orderIndex,
                                                        normLeft = item.bubble.normLeft,
                                                        normTop = item.bubble.normTop,
                                                        normRight = item.bubble.normRight,
                                                        normBottom = item.bubble.normBottom,
                                                        confidence = item.bubble.confidence,
                                                    )
                                                }
                                                bubbleDao.replaceBubblesForPage(comicId, detected.pageIndex, entities)
                                                comicDao.updateProgress(
                                                    comicId = comicId,
                                                    status = ProcessingStatus.PROCESSING,
                                                    processedPages = nextProcessedCount,
                                                    estimatedSecondsRemaining = etaSeconds,
                                                )
                                                true
                                            }
                                            if (!stillActive) {
                                                abortedOrInactive = true
                                                pipelineAborted.set(true)
                                                decodedChannel.cancel()
                                                detectedChannel.cancel()
                                                break
                                            }
                                            processedCount = nextProcessedCount

                                            if (nowMs - lastNotificationMs >= NOTIFICATION_UPDATE_INTERVAL_MS ||
                                                processedCount == totalPages
                                            ) {
                                                lastNotificationMs = nowMs
                                                updateProgressNotification(
                                                    title = comic.title,
                                                    processed = processedCount,
                                                    total = totalPages,
                                                    etaSeconds = etaSeconds,
                                                )
                                            }
                                            yield()
                                        } finally {
                                            recycleQuietly(detected.bitmap)
                                        }
                                    }
                                } finally {
                                    detectedChannel.cancel()
                                }
                            }

                            postProcessJob.join()
                            detectorJob.join()
                            decoderJob.join()
                        }
                    } finally {
                        decodedChannel.cancel()
                        detectedChannel.cancel()
                    }
                }

                if (stoppedByWorkManager || isStopped) {
                    return SingleComicOutcome.STOPPED_BY_WORK_MANAGER
                }
                if (abortedOrInactive || requestedAbortComicId.get() == comicId) {
                    if (!comicFile.exists() || comicDao.getComicById(comicId) == null) {
                        clearCbrCacheQuietly(comicFile, expectedCbrCacheDir)
                    }
                    return SingleComicOutcome.COMPLETED_OR_SKIPPED
                }

                val chapterDao = db.chapterDao()
                val detectedChapters = if (!isStopped &&
                    requestedAbortComicId.get() != comicId &&
                    chapterDao.countChaptersForComic(comicId) == 0
                ) {
                    try {
                        val bubbleCounts = bubbleDao.getBubblesForComic(comicId)
                            .groupingBy { it.pageIndex }
                            .eachCount()
                        ChapterDetector.detect(
                            pageSource = source,
                            comicTitle = comic.title,
                            bubbleCountsByPage = bubbleCounts,
                        ).map { it.toEntity(comicId) }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Log.w(TAG, "Chapter scan failed for comic $comicId", t)
                        null
                    }
                } else {
                    null
                }

                db.withTransaction {
                    val currentComic = comicDao.getComicById(comicId)
                    if (currentComic != null &&
                        currentComic.processingStatus == ProcessingStatus.PROCESSING &&
                        requestedAbortComicId.get() != comicId
                    ) {
                        if (detectedChapters != null) {
                            chapterDao.replaceChaptersForComic(comicId, detectedChapters)
                            comicDao.updateChaptersScanned(comicId, true)
                        }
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
            var comicStillExists = false
            db.withTransaction {
                val currentComic = comicDao.getComicById(comicId)
                comicStillExists = currentComic != null
                if (currentComic != null && currentComic.processingStatus == ProcessingStatus.PROCESSING) {
                    comicDao.updateProgress(
                        comicId = comicId,
                        status = ProcessingStatus.FAILED,
                        processedPages = processedCount,
                        estimatedSecondsRemaining = 0,
                    )
                }
            }
            if (!comicStillExists || !comicFile.exists()) {
                clearCbrCacheQuietly(comicFile, expectedCbrCacheDir)
            }
        } finally {
            currentlyProcessingComicId.compareAndSet(comicId, -1L)
            requestedAbortComicId.compareAndSet(comicId, -1L)
        }

        return SingleComicOutcome.COMPLETED_OR_SKIPPED
    }

    private fun clearCbrCacheQuietly(comicFile: File, expectedCacheDir: File) {
        runCatching { CbrPageSource.clearCacheForFile(applicationContext.cacheDir, comicFile) }
        runCatching {
            if (expectedCacheDir.exists()) {
                expectedCacheDir.deleteRecursively()
            }
        }
    }

    private fun ensureNotificationChannel() {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            "Comic Indexing",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Shows progress while BubbleReader detects speech bubbles in the background."
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private suspend fun promoteToForeground(
        title: String,
        processed: Int,
        total: Int,
        etaSeconds: Int,
    ): Boolean {
        val notification = buildNotification(title, processed, total, etaSeconds)
        val info = createForegroundInfo(notification)
        return try {
            setForeground(info)
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: IllegalStateException) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is ForegroundServiceStartNotAllowedException
            ) {
                Log.w(TAG, "Foreground service start not allowed for indexing worker", e)
            } else {
                Log.w(TAG, "Unable to promote indexing worker to foreground", e)
            }
            false
        } catch (se: SecurityException) {
            Log.w(TAG, "Missing permission to promote indexing worker to foreground", se)
            false
        }
    }

    private fun updateProgressNotification(
        title: String,
        processed: Int,
        total: Int,
        etaSeconds: Int,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                applicationContext,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        val notification = buildNotification(title, processed, total, etaSeconds)
        try {
            manager.notify(NOTIFICATION_ID, notification)
        } catch (se: SecurityException) {
            Log.w(TAG, "Unable to post indexing progress notification", se)
        }
    }

    private fun cancelProgressNotification() {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        runCatching { manager.cancel(NOTIFICATION_ID) }
    }

    private fun buildNotification(
        title: String,
        processed: Int,
        total: Int,
        etaSeconds: Int,
    ): Notification {
        val openAppIntent = Intent(applicationContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            applicationContext,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val contentText = if (total > 0) {
            val eta = ComicQueuePlanner.formatEtaDuration(etaSeconds)
            "Page $processed / $total • $eta"
        } else {
            "Preparing pages…"
        }

        return NotificationCompat.Builder(applicationContext, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle("Indexing $title")
            .setContentText(contentText)
            .setProgress(total.coerceAtLeast(0), processed.coerceIn(0, total.coerceAtLeast(0)), total <= 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(contentIntent)
            .build()
    }

    private fun createForegroundInfo(notification: Notification): ForegroundInfo {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val QUEUE_WORK_NAME = "bubble_index_queue"
        const val WORK_TAG_QUEUE = "bubble_index_queue_tag"
        private const val TAG = "BubbleIndexWorker"
        private const val NOTIFICATION_CHANNEL_ID = "bubble_indexing"
        private const val NOTIFICATION_ID = 4201
        private const val NOTIFICATION_UPDATE_INTERVAL_MS = 750L
        private const val DETECTION_MAX_DIMENSION = 1280
        private const val PIPELINE_BUFFER_CAPACITY = 1
        private const val EMA_ALPHA = 0.35
        private const val INTER_COMIC_PACING_MS = 100L

        private val queueMutex = Mutex()
        private val currentlyProcessingComicId = AtomicLong(-1L)
        private val requestedAbortComicId = AtomicLong(-1L)
        private val queueDispatcher: ExecutorCoroutineDispatcher = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "BubbleIndexQueue").apply {
                priority = Thread.NORM_PRIORITY - 1
                isDaemon = true
            }
        }.asCoroutineDispatcher()

        fun requestAbortComic(comicId: Long) {
            if (currentlyProcessingComicId.get() == comicId) {
                requestedAbortComicId.set(comicId)
            }
        }

        private fun recycleQuietly(bitmap: Bitmap?) {
            if (bitmap != null && !bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }
}
