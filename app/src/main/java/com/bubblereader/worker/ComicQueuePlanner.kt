package com.bubblereader.worker

import androidx.work.WorkInfo
import com.bubblereader.data.db.ComicEntity
import com.bubblereader.data.model.ProcessingStatus

object ComicQueuePlanner {
    private val queueComparator: Comparator<ComicEntity> = compareBy(
        { if (it.processingStatus == ProcessingStatus.PROCESSING) 0 else 1 },
        { it.createdAt },
        { it.id },
    )

    fun selectNextPendingComic(comics: List<ComicEntity>): ComicEntity? {
        return comics
            .asSequence()
            .filter {
                it.processingStatus == ProcessingStatus.PROCESSING ||
                    it.processingStatus == ProcessingStatus.QUEUED
            }
            .minWithOrNull(queueComparator)
    }

    fun computeQueuePositions(comics: List<ComicEntity>): Map<Long, Int> {
        val queued = comics
            .filter { it.processingStatus == ProcessingStatus.QUEUED }
            .sortedWith(compareBy({ it.createdAt }, { it.id }))
        if (queued.isEmpty()) return emptyMap()
        return buildMap(queued.size) {
            queued.forEachIndexed { index, comic ->
                put(comic.id, index + 1)
            }
        }
    }

    fun computeQueueSummary(comics: List<ComicEntity>): QueueSummary? {
        val pending = comics
            .filter {
                it.processingStatus == ProcessingStatus.PROCESSING ||
                    it.processingStatus == ProcessingStatus.QUEUED
            }
            .sortedWith(queueComparator)
        val active = pending.firstOrNull() ?: return null
        val waitingCount = (pending.size - 1).coerceAtLeast(0)
        val totalRemainingSeconds = pending.sumOf { it.estimatedSecondsRemaining.coerceAtLeast(0) }
        return QueueSummary(
            activeComic = active,
            waitingCount = waitingCount,
            totalPendingCount = pending.size,
            totalRemainingSeconds = totalRemainingSeconds,
        )
    }

    fun shouldEnqueueQueueWork(states: List<WorkInfo.State>): Boolean {
        val hasDeadChainNode = states.any {
            it == WorkInfo.State.FAILED || it == WorkInfo.State.CANCELLED
        }
        if (hasDeadChainNode) return true
        val hasBlockedSuccessor = states.any { it == WorkInfo.State.BLOCKED }
        return !hasBlockedSuccessor
    }

    fun hasScheduledOrActiveWork(states: List<WorkInfo.State>): Boolean {
        return states.any {
            it == WorkInfo.State.ENQUEUED ||
                it == WorkInfo.State.RUNNING ||
                it == WorkInfo.State.BLOCKED
        }
    }

    fun formatEtaDuration(seconds: Int): String {
        if (seconds <= 0) return "soon"
        if (seconds < 60) return "~${seconds}s"
        val minutes = seconds / 60
        val remSeconds = seconds % 60
        return if (remSeconds != 0) "~${minutes}m ${remSeconds}s" else "~${minutes}m"
    }

    fun formatBatchImportMessage(importedCount: Int, failedCount: Int): String? {
        if (importedCount <= 0) return null
        if (importedCount == 1 && failedCount == 0) {
            return "Added to processing queue"
        }
        return if (failedCount == 0) {
            "Queued $importedCount comics (processing 1 at a time)"
        } else {
            "Queued $importedCount comics ($failedCount failed)"
        }
    }
}
