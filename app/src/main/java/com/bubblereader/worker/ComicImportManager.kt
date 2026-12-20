package com.bubblereader.worker

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.room.withTransaction
import androidx.work.BackoffPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.bubblereader.comic.CbrPageSource
import com.bubblereader.comic.ComicFormatDetector
import com.bubblereader.comic.ComicPageSourceFactory
import com.bubblereader.comic.NaturalSortComparator
import com.bubblereader.data.db.BubbleReaderDatabase
import com.bubblereader.data.db.ComicEntity
import com.bubblereader.data.model.ProcessingStatus
import com.bubblereader.data.model.ReadingDirection
import com.bubblereader.data.model.ReadingMode
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

class ComicImportManager(
    context: Context,
    private val database: BubbleReaderDatabase,
) {
    private val appContext = context.applicationContext
    private val comicDao = database.comicDao()
    private val bubbleDao = database.bubbleDao()
    private val comicsDir = File(appContext.filesDir, "comics").apply { mkdirs() }
    private val coversDir = File(appContext.filesDir, "covers").apply { mkdirs() }
    private val workManager = WorkManager.getInstance(appContext)
    private val enqueueMutex = Mutex()
    private val lastCreatedTimestamp = AtomicLong(0L)

    fun inspectPickedUri(uri: Uri): PendingComicImport? {
        val displayName = resolveDisplayName(uri) ?: "Untitled Comic"
        val mimeType = runCatching {
            appContext.contentResolver.getType(uri)
        }.getOrNull().orEmpty()
        val format = ComicFormatDetector.detectFromMetadata(displayName, mimeType)
            ?: sniffFormatFromUri(uri)
            ?: return null
        val suggestedTitle = displayName
            .substringBeforeLast('.')
            .replace('_', ' ')
            .trim()
            .ifBlank { "Untitled Comic" }
        return PendingComicImport(
            uri = uri,
            suggestedTitle = suggestedTitle,
            format = format,
        )
    }

    suspend fun inspectPickedUris(uris: List<Uri>): BatchUriInspection = withContext(Dispatchers.IO) {
        val uniqueUris = uris.distinct()
        val valid = ArrayList<PendingComicImport>(uniqueUris.size)
        var skipped = 0
        for (uri in uniqueUris) {
            val inspected = inspectPickedUri(uri)
            if (inspected != null) {
                valid.add(inspected)
            } else {
                skipped++
            }
            yield()
        }
        valid.sortWith { a, b ->
            NaturalSortComparator.compare(a.suggestedTitle, b.suggestedTitle)
        }
        BatchUriInspection(
            validItems = valid,
            skippedCount = skipped,
        )
    }

    suspend fun importComic(
        pending: PendingComicImport,
        title: String,
        readingDirection: ReadingDirection,
        readingMode: ReadingMode = ReadingMode.PAGED,
    ): Result<Long> = withContext(Dispatchers.IO) {
        val fileId = UUID.randomUUID().toString()
        val initialExt = when (pending.format.uppercase(Locale.ROOT)) {
            ComicFormatDetector.FORMAT_PDF -> "pdf"
            ComicFormatDetector.FORMAT_CBR -> "cbr"
            else -> "cbz"
        }
        val destFile = File(comicsDir, "$fileId.$initialExt")
        val coverFile = File(coversDir, "$fileId.jpg")

        val comicId = try {
            val inputStream = appContext.contentResolver.openInputStream(pending.uri)
                ?: throw IOException("Cannot read selected comic file.")
            inputStream.use { input ->
                FileOutputStream(destFile).use { output ->
                    input.copyTo(output, bufferSize = 32768)
                    output.fd.sync()
                }
            }

            val actualFormat = ComicFormatDetector.detectFromFile(destFile) ?: pending.format
            val pageCount = ComicPageSourceFactory.open(destFile, actualFormat, appContext.cacheDir).use { source ->
                val count = source.pageCount
                if (count <= 0) {
                    throw IllegalArgumentException("Comic archive contains no readable pages.")
                }
                val coverBitmap = source.decodePage(0, COVER_MAX_DIMENSION)
                if (coverBitmap != null) {
                    try {
                        val compressed = FileOutputStream(coverFile).use { out ->
                            coverBitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
                        }
                        if (!compressed) {
                            coverFile.delete()
                        }
                    } finally {
                        if (!coverBitmap.isRecycled) {
                            coverBitmap.recycle()
                        }
                    }
                }
                count
            }

            val resolvedTitle = title.trim().ifBlank { pending.suggestedTitle }
            val entity = ComicEntity(
                title = resolvedTitle,
                localFilePath = destFile.absolutePath,
                coverImagePath = if (coverFile.exists() && coverFile.length() > 0L) coverFile.absolutePath else "",
                format = actualFormat,
                pageCount = pageCount,
                readingDirection = readingDirection,
                readingMode = readingMode,
                processingStatus = ProcessingStatus.QUEUED,
                processedPages = 0,
                estimatedSecondsRemaining = pageCount * 2,
                lastReadPage = 0,
                createdAt = nextMonotonicTimestamp(),
            )
            comicDao.insertComic(entity)
        } catch (ce: CancellationException) {
            runCatching { CbrPageSource.clearCacheForFile(appContext.cacheDir, destFile) }
            destFile.delete()
            coverFile.delete()
            throw ce
        } catch (t: Throwable) {
            runCatching { CbrPageSource.clearCacheForFile(appContext.cacheDir, destFile) }
            destFile.delete()
            coverFile.delete()
            return@withContext Result.failure(t)
        }

        try {
            enqueueQueueProcessing()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "Comic $comicId imported, but failed to enqueue background indexing", t)
        }
        Result.success(comicId)
    }

    suspend fun importComicsBatch(
        items: List<PendingComicImport>,
        readingDirection: ReadingDirection,
        readingMode: ReadingMode = ReadingMode.PAGED,
        singleTitleOverride: String? = null,
        onProgress: (BatchImportProgress) -> Unit = {},
    ): BatchImportResult = withContext(Dispatchers.IO) {
        if (items.isEmpty()) {
            return@withContext BatchImportResult(
                importedComicIds = emptyList(),
                failedTitles = emptyList(),
            )
        }
        val importedIds = ArrayList<Long>(items.size)
        val failedTitles = ArrayList<String>()
        items.forEachIndexed { index, item ->
            val resolvedTitle = if (items.size == 1 && !singleTitleOverride.isNullOrBlank()) {
                singleTitleOverride
            } else {
                item.suggestedTitle
            }
            onProgress(
                BatchImportProgress(
                    currentIndex = index + 1,
                    totalCount = items.size,
                    currentTitle = resolvedTitle,
                ),
            )
            importComic(
                pending = item,
                title = resolvedTitle,
                readingDirection = readingDirection,
                readingMode = readingMode,
            ).onSuccess { comicId ->
                importedIds.add(comicId)
            }.onFailure {
                failedTitles.add(resolvedTitle)
            }
            yield()
        }
        BatchImportResult(
            importedComicIds = importedIds,
            failedTitles = failedTitles,
        )
    }

    suspend fun enqueueReindex(comicId: Long) = withContext(Dispatchers.IO) {
        BubbleIndexWorker.requestAbortComic(comicId)
        var enqueued = false
        database.withTransaction {
            val comic = comicDao.getComicById(comicId) ?: return@withTransaction
            bubbleDao.deleteBubblesForComic(comicId)
            comicDao.updateProgress(
                comicId = comicId,
                status = ProcessingStatus.QUEUED,
                processedPages = 0,
                estimatedSecondsRemaining = comic.pageCount * 2,
            )
            enqueued = true
        }
        if (enqueued) {
            enqueueQueueProcessing()
        }
    }

    fun cancelWork(comicId: Long) {
        BubbleIndexWorker.requestAbortComic(comicId)
    }

    suspend fun resumeQueueIfPending() = withContext(Dispatchers.IO) {
        val pendingCount = comicDao.countPendingComics()
        if (pendingCount <= 0) return@withContext
        enqueueMutex.withLock {
            if (!ComicQueuePlanner.hasScheduledOrActiveWork(readQueueWorkStates())) {
                enqueueSequentialQueueRequest()
            }
        }
    }

    private suspend fun enqueueQueueProcessing() {
        enqueueMutex.withLock {
            if (ComicQueuePlanner.shouldEnqueueQueueWork(readQueueWorkStates())) {
                enqueueSequentialQueueRequest()
            }
        }
    }

    private fun readQueueWorkStates(): List<WorkInfo.State> {
        return runCatching {
            workManager.getWorkInfosForUniqueWork(BubbleIndexWorker.QUEUE_WORK_NAME)
                .get()
                .map { it.state }
        }.getOrDefault(emptyList())
    }

    private fun enqueueSequentialQueueRequest() {
        val request = OneTimeWorkRequestBuilder<BubbleIndexWorker>()
            .addTag(BubbleIndexWorker.WORK_TAG_QUEUE)
            .setBackoffCriteria(BackoffPolicy.LINEAR, 10L, TimeUnit.SECONDS)
            .build()
        workManager.enqueueUniqueWork(
            BubbleIndexWorker.QUEUE_WORK_NAME,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request,
        )
    }

    private fun nextMonotonicTimestamp(): Long {
        while (true) {
            val prev = lastCreatedTimestamp.get()
            val candidate = maxOf(System.currentTimeMillis(), prev + 1L)
            if (lastCreatedTimestamp.compareAndSet(prev, candidate)) {
                return candidate
            }
        }
    }

    private fun sniffFormatFromUri(uri: Uri): String? {
        return runCatching {
            appContext.contentResolver.openInputStream(uri)?.use { stream ->
                val header = ByteArray(8)
                var totalRead = 0
                while (totalRead < header.size) {
                    val read = stream.read(header, totalRead, header.size - totalRead)
                    if (read <= 0) break
                    totalRead += read
                }
                if (totalRead >= 4) {
                    ComicFormatDetector.detectFromMagicBytes(header.copyOf(totalRead))
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    private fun resolveDisplayName(uri: Uri): String? {
        val queriedName = runCatching {
            appContext.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        cursor.getString(idx)?.takeIf { it.isNotBlank() }
                    } else {
                        null
                    }
                } else {
                    null
                }
            }
        }.getOrNull()
        return queriedName ?: uri.lastPathSegment?.substringAfterLast('/')
    }

    companion object {
        private const val TAG = "ComicImportManager"
        private const val COVER_MAX_DIMENSION = 512
    }
}
