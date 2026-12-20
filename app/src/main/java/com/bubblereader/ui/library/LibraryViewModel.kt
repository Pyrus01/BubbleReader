package com.bubblereader.ui.library

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.bubblereader.BubbleReaderApplication
import com.bubblereader.data.db.ComicEntity
import com.bubblereader.data.model.ReadingDirection
import com.bubblereader.data.model.ReadingMode
import com.bubblereader.data.repository.ModelUiState
import com.bubblereader.worker.BatchImportProgress
import com.bubblereader.worker.ComicQueuePlanner
import com.bubblereader.worker.PendingComicImport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class LibraryViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as BubbleReaderApplication
    private val comicRepository = app.comicRepository
    private val importManager = app.comicImportManager
    private val modelRepository = app.modelRepository

    val comics: StateFlow<List<ComicEntity>> = comicRepository
        .observeAllComics()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = emptyList()
        )

    val modelUiState: StateFlow<ModelUiState> = modelRepository.uiState

    private val _pendingImports = MutableStateFlow<List<PendingComicImport>>(emptyList())
    val pendingImports: StateFlow<List<PendingComicImport>> = _pendingImports.asStateFlow()

    private val _isImporting = MutableStateFlow(false)
    val isImporting: StateFlow<Boolean> = _isImporting.asStateFlow()

    private val _importProgress = MutableStateFlow<BatchImportProgress?>(null)
    val importProgress: StateFlow<BatchImportProgress?> = _importProgress.asStateFlow()

    private val _userMessages = Channel<String>(Channel.BUFFERED)
    val userMessages: Flow<String> = _userMessages.receiveAsFlow()

    private var inspectJob: Job? = null
    private var modelOperationJob: Job? = null

    private fun emitMessage(message: String) {
        _userMessages.trySend(message)
    }

    fun onComicFilesPicked(uris: List<Uri>) {
        if (uris.isEmpty() || _isImporting.value || inspectJob?.isActive == true) return
        inspectJob = viewModelScope.launch {
            val inspection = importManager.inspectPickedUris(uris)
            if (_isImporting.value) return@launch
            if (inspection.validItems.isEmpty()) {
                emitMessage("Unsupported files. Choose .cbz, .cbr, or .pdf comics.")
            } else {
                _pendingImports.value = inspection.validItems
                if (inspection.skippedCount > 0) {
                    emitMessage("Skipped ${inspection.skippedCount} unsupported file(s).")
                }
            }
        }
    }

    fun removePendingImport(item: PendingComicImport) {
        if (_isImporting.value) return
        _pendingImports.value = _pendingImports.value.filterNot { it.uri == item.uri }
    }

    fun dismissImportDialog() {
        if (!_isImporting.value) {
            _pendingImports.value = emptyList()
        }
    }

    fun confirmBatchImport(
        singleTitleOverride: String?,
        readingDirection: ReadingDirection,
        readingMode: ReadingMode = ReadingMode.PAGED
    ) {
        val items = _pendingImports.value
        if (items.isEmpty() || _isImporting.value) return

        _isImporting.value = true
        val initialTitle = if (items.size == 1 && !singleTitleOverride.isNullOrBlank()) {
            singleTitleOverride
        } else {
            items.first().suggestedTitle
        }
        _importProgress.value = BatchImportProgress(1, items.size, initialTitle)

        viewModelScope.launch {
            try {
                val result = importManager.importComicsBatch(
                    items = items,
                    readingDirection = readingDirection,
                    readingMode = readingMode,
                    singleTitleOverride = singleTitleOverride,
                    onProgress = { progress ->
                        _importProgress.value = progress
                    }
                )

                _pendingImports.value = emptyList()

                val msg = ComicQueuePlanner.formatBatchImportMessage(
                    result.importedComicIds.size,
                    result.failedTitles.size
                )
                if (msg != null) {
                    emitMessage(msg)
                } else if (result.failedTitles.isNotEmpty()) {
                    emitMessage("Failed to import \"${result.failedTitles.first()}\".")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emitMessage(e.message ?: "Failed to import comics.")
            } finally {
                _isImporting.value = false
                _importProgress.value = null
            }
        }
    }

    fun toggleReadingDirection(comic: ComicEntity) {
        val next = if (comic.readingDirection == ReadingDirection.LTR) {
            ReadingDirection.RTL
        } else {
            ReadingDirection.LTR
        }
        viewModelScope.launch {
            comicRepository.updateReadingDirectionAndResort(comic.id, next)
            emitMessage("Reading direction updated to ${next.name}.")
        }
    }

    fun toggleReadingMode(comic: ComicEntity) {
        val next = if (comic.readingMode == ReadingMode.WEBTOON) {
            ReadingMode.PAGED
        } else {
            ReadingMode.WEBTOON
        }
        viewModelScope.launch {
            comicRepository.updateReadingMode(comic.id, next)
            val label = if (next == ReadingMode.WEBTOON) "Webtoon" else "Paged"
            emitMessage("Viewing mode set to $label.")
        }
    }

    fun toggleComicCompleted(comic: ComicEntity) {
        val nextCompleted = !comic.isCompleted
        val resetPage = !nextCompleted && comic.pageCount > 0 && comic.lastReadPage >= comic.pageCount - 1
        viewModelScope.launch {
            comicRepository.setComicCompleted(comic.id, nextCompleted, resetPage)
            emitMessage(
                if (nextCompleted) {
                    "Marked \"${comic.title}\" as completed."
                } else {
                    "Marked \"${comic.title}\" as unread."
                }
            )
        }
    }

    fun setRunCompleted(runTitle: String, comics: List<ComicEntity>, isCompleted: Boolean) {
        if (comics.isEmpty()) return
        viewModelScope.launch {
            comicRepository.setComicsCompleted(comics.map { it.id }, isCompleted)
            emitMessage(
                if (isCompleted) {
                    "Marked all ${comics.size} issues of \"$runTitle\" as completed."
                } else {
                    "Marked all ${comics.size} issues of \"$runTitle\" as unread."
                }
            )
        }
    }

    fun reindexComic(comicId: Long) {
        viewModelScope.launch {
            comicRepository.reindexComic(comicId)
            emitMessage("Added to processing queue.")
        }
    }

    fun deleteComic(comic: ComicEntity) {
        viewModelScope.launch {
            comicRepository.deleteComic(comic)
            emitMessage("Deleted \"${comic.title}\".")
        }
    }

    fun importModelFromUri(uri: Uri) {
        if (modelOperationJob?.isActive == true) return
        modelOperationJob = viewModelScope.launch {
            modelRepository.importModelFromUri(uri)
        }
    }

    fun downloadModelFromUrl(url: String) {
        if (modelOperationJob?.isActive == true) return
        modelOperationJob = viewModelScope.launch {
            modelRepository.downloadModelFromUrl(url)
        }
    }

    fun deleteCustomModel() {
        if (modelOperationJob?.isActive == true) return
        modelOperationJob = viewModelScope.launch {
            modelRepository.deleteCustomModel()
        }
    }

    fun clearModelStatusMessage() {
        modelRepository.clearStatusMessage()
    }

    fun showMessage(message: String) {
        emitMessage(message)
    }
}
