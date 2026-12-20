package com.bubblereader.ui.library

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CollectionsBookmark
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.ViewDay
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MediumExtendedFloatingActionButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.bubblereader.data.db.ComicEntity
import com.bubblereader.data.model.ProcessingStatus
import com.bubblereader.data.model.ReadingDirection
import com.bubblereader.data.model.ReadingMode
import com.bubblereader.data.repository.ModelUiState
import com.bubblereader.ui.theme.Spacing
import com.bubblereader.ui.theme.monoLabelStyle
import com.bubblereader.ui.theme.monoSmallStyle
import com.bubblereader.worker.ComicQueuePlanner
import com.bubblereader.worker.QueueSummary
import java.io.File
import java.util.Locale

private val StringSetSaver = listSaver<Set<String>, String>(
    save = { it.toList() },
    restore = { it.toSet() }
)

private val CompletedCoverColorFilter: ColorFilter = ColorFilter.colorMatrix(
    ColorMatrix().apply {
        setToSaturation(0f)
        timesAssign(
            ColorMatrix(
                floatArrayOf(
                    0.72f, 0f, 0f, 0f, 18f,
                    0f, 0.72f, 0f, 0f, 18f,
                    0f, 0f, 0.72f, 0f, 18f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
        )
    }
)

@OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalFoundationApi::class
)
@Composable
fun LibraryScreen(
    viewModel: LibraryViewModel,
    onOpenComic: (Long) -> Unit
) {
    val comics by viewModel.comics.collectAsStateWithLifecycle()
    val modelUiState by viewModel.modelUiState.collectAsStateWithLifecycle()
    val pendingImports by viewModel.pendingImports.collectAsStateWithLifecycle()
    val importProgress by viewModel.importProgress.collectAsStateWithLifecycle()

    var showModelManager by rememberSaveable { mutableStateOf(false) }
    var selectedFilter by rememberSaveable { mutableStateOf(LibraryFilter.ALL) }
    var expandedRunKeys by rememberSaveable(stateSaver = StringSetSaver) {
        mutableStateOf(emptySet())
    }
    var selectedComicIdForDetail by rememberSaveable { mutableStateOf<Long?>(null) }
    var selectedComicIdForSheet by rememberSaveable { mutableStateOf<Long?>(null) }
    var selectedRunKeyForSheet by rememberSaveable { mutableStateOf<String?>(null) }
    var comicIdPendingDelete by rememberSaveable { mutableStateOf<Long?>(null) }

    val snackbarHostState = remember { SnackbarHostState() }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val gridState = rememberLazyGridState()
    val fabExpanded by remember {
        derivedStateOf { gridState.firstVisibleItemIndex == 0 }
    }

    val filteredComics = remember(comics, selectedFilter) {
        when (selectedFilter) {
            LibraryFilter.ALL -> comics
            LibraryFilter.WESTERN -> comics.filter { it.readingDirection == ReadingDirection.LTR }
            LibraryFilter.MANGA -> comics.filter { it.readingDirection == ReadingDirection.RTL }
        }
    }

    val shelfEntries = remember(filteredComics) {
        ComicRunGrouper.groupAndSort(filteredComics)
    }

    val queuePositions = remember(comics) {
        ComicQueuePlanner.computeQueuePositions(comics)
    }

    val queueSummary = remember(comics) {
        ComicQueuePlanner.computeQueueSummary(comics)
    }

    val continueReadingComic = remember(shelfEntries) {
        ComicRunGrouper.pickContinueReading(shelfEntries)
    }

    val selectedDetailComic = remember(filteredComics, shelfEntries, selectedComicIdForDetail) {
        filteredComics.firstOrNull { it.id == selectedComicIdForDetail }
            ?: when (val entry = shelfEntries.firstOrNull()) {
                null -> null
                is LibraryShelfEntry.Single -> entry.comic
                is LibraryShelfEntry.Run -> entry.nextUnreadIssue?.comic ?: entry.coverComic
            }
    }

    val selectedComicForSheet = remember(comics, selectedComicIdForSheet) {
        selectedComicIdForSheet?.let { id -> comics.firstOrNull { it.id == id } }
    }

    val selectedRunForSheet = remember(shelfEntries, selectedRunKeyForSheet) {
        selectedRunKeyForSheet?.let { key ->
            shelfEntries.filterIsInstance<LibraryShelfEntry.Run>().firstOrNull { it.runKey == key }
        }
    }

    val comicPendingDelete = remember(comics, comicIdPendingDelete) {
        comicIdPendingDelete?.let { id -> comics.firstOrNull { it.id == id } }
    }

    val isLibraryEmpty = comics.isEmpty()
    LaunchedEffect(isLibraryEmpty) {
        if (isLibraryEmpty) {
            scrollBehavior.state.heightOffset = 0f
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.userMessages.collect { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

    val comicPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.onComicFilesPicked(uris)
        }
    }

    val launchComicPicker = remember(comicPickerLauncher) {
        {
            comicPickerLauncher.launch(
                arrayOf(
                    "application/pdf",
                    "application/zip",
                    "application/x-cbz",
                    "application/vnd.comicbook+zip",
                    "application/x-cbr",
                    "application/vnd.comicbook-rar",
                    "application/x-rar-compressed",
                    "application/vnd.rar",
                    "application/rar",
                    "application/octet-stream",
                    "*/*"
                )
            )
        }
    }

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text("BubbleReader") },
                subtitle = {
                    val issueLabel = when (comics.size) {
                        0 -> "Offline comic & manga shelf"
                        1 -> "1 issue • 100% on-device"
                        else -> "${comics.size} issues • 100% on-device"
                    }
                    Text(
                        text = issueLabel,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                actions = {
                    ModelStatusPill(
                        modelUiState = modelUiState,
                        onClick = {
                            viewModel.clearModelStatusMessage()
                            showModelManager = true
                        },
                        modifier = Modifier.padding(end = Spacing.m)
                    )
                },
                scrollBehavior = scrollBehavior
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        floatingActionButton = {
            if (comics.isNotEmpty()) {
                MediumExtendedFloatingActionButton(
                    text = { Text("Import comics") },
                    icon = {
                        Icon(
                            imageVector = Icons.Rounded.Add,
                            contentDescription = "Import comics"
                        )
                    },
                    onClick = launchComicPicker,
                    expanded = fabExpanded,
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        },
        containerColor = MaterialTheme.colorScheme.surface
    ) { innerPadding ->
        val layoutDirection = LocalLayoutDirection.current
        val bottomInset = innerPadding.calculateBottomPadding()
        val scrollableBottomPadding = bottomInset + 104.dp

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    start = innerPadding.calculateStartPadding(layoutDirection),
                    top = innerPadding.calculateTopPadding(),
                    end = innerPadding.calculateEndPadding(layoutDirection)
                )
        ) {
            val isExpanded = maxWidth >= 840.dp
            val isMedium = maxWidth >= 600.dp
            val sideMargin = if (isMedium) Spacing.xl else Spacing.l
            val gridColumns = when {
                maxWidth >= 1200.dp -> 4
                isExpanded || isMedium -> 3
                else -> 2
            }

            if (comics.isEmpty()) {
                EmptyLibraryPlaceholder(
                    onImportClick = launchComicPicker,
                    bottomInset = bottomInset,
                    modifier = Modifier.fillMaxSize()
                )
            } else if (isExpanded) {
                val toggleRunExpanded: (String) -> Unit = remember {
                    { runKey ->
                        expandedRunKeys = if (runKey in expandedRunKeys) {
                            expandedRunKeys - runKey
                        } else {
                            expandedRunKeys + runKey
                        }
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = sideMargin),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xl)
                ) {
                    ComicShelfGrid(
                        entries = shelfEntries,
                        expandedRunKeys = expandedRunKeys,
                        heroComic = continueReadingComic,
                        queueSummary = queueSummary,
                        queuePositions = queuePositions,
                        selectedFilter = selectedFilter,
                        onSelectFilter = { selectedFilter = it },
                        columns = gridColumns,
                        sideMargin = 0.dp,
                        bottomContentPadding = scrollableBottomPadding,
                        gridState = gridState,
                        selectedComicId = selectedDetailComic?.id,
                        onComicClick = { comic -> selectedComicIdForDetail = comic.id },
                        onToggleRunExpanded = toggleRunExpanded,
                        onRunLongClick = { run -> selectedRunKeyForSheet = run.runKey },
                        onToggleCompleted = { comic -> viewModel.toggleComicCompleted(comic) },
                        onHeroReadClick = { comic -> onOpenComic(comic.id) },
                        onComicLongClick = { comic -> selectedComicIdForSheet = comic.id },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                    )

                    ExpandedComicDetailPane(
                        comic = selectedDetailComic,
                        queuePosition = selectedDetailComic?.let { queuePositions[it.id] },
                        bottomContentPadding = scrollableBottomPadding,
                        onRead = { comic -> onOpenComic(comic.id) },
                        onToggleCompleted = { comic -> viewModel.toggleComicCompleted(comic) },
                        onToggleReadingMode = { comic -> viewModel.toggleReadingMode(comic) },
                        onToggleDirection = { comic -> viewModel.toggleReadingDirection(comic) },
                        onReindex = { comic -> viewModel.reindexComic(comic.id) },
                        onDelete = { comic -> comicIdPendingDelete = comic.id },
                        modifier = Modifier
                            .width(360.dp)
                            .fillMaxHeight()
                            .padding(top = Spacing.m)
                    )
                }
            } else {
                ComicShelfGrid(
                    entries = shelfEntries,
                    expandedRunKeys = expandedRunKeys,
                    heroComic = continueReadingComic,
                    queueSummary = queueSummary,
                    queuePositions = queuePositions,
                    selectedFilter = selectedFilter,
                    onSelectFilter = { selectedFilter = it },
                    columns = gridColumns,
                    sideMargin = sideMargin,
                    bottomContentPadding = scrollableBottomPadding,
                    gridState = gridState,
                    selectedComicId = null,
                    onComicClick = { comic ->
                        when (comic.processingStatus) {
                            ProcessingStatus.READY -> onOpenComic(comic.id)
                            ProcessingStatus.PROCESSING -> viewModel.showMessage(
                                "Indexing \"${comic.title}\" (${comic.processedPages}/${comic.pageCount})"
                            )
                            ProcessingStatus.QUEUED -> {
                                val position = queuePositions[comic.id] ?: 1
                                viewModel.showMessage(
                                    "\"${comic.title}\" is queued (#$position) — starts automatically next."
                                )
                            }
                            ProcessingStatus.FAILED -> viewModel.showMessage(
                                "Indexing failed. Hold card to re-index."
                            )
                        }
                    },
                    onToggleRunExpanded = { runKey ->
                        expandedRunKeys = if (runKey in expandedRunKeys) {
                            expandedRunKeys - runKey
                        } else {
                            expandedRunKeys + runKey
                        }
                    },
                    onRunLongClick = { run -> selectedRunKeyForSheet = run.runKey },
                    onToggleCompleted = { comic -> viewModel.toggleComicCompleted(comic) },
                    onHeroReadClick = { comic -> onOpenComic(comic.id) },
                    onComicLongClick = { comic -> selectedComicIdForSheet = comic.id },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }

    if (pendingImports.isNotEmpty()) {
        ImportComicDialog(
            pendingItems = pendingImports,
            importProgress = importProgress,
            onConfirm = { singleTitle, direction, readingMode ->
                viewModel.confirmBatchImport(singleTitle, direction, readingMode)
            },
            onRemoveItem = { item -> viewModel.removePendingImport(item) },
            onDismiss = { viewModel.dismissImportDialog() }
        )
    }

    if (showModelManager) {
        ModelManagerDialog(
            modelUiState = modelUiState,
            onImportFromUri = { viewModel.importModelFromUri(it) },
            onDownloadFromUrl = { viewModel.downloadModelFromUrl(it) },
            onDeleteCustomModel = { viewModel.deleteCustomModel() },
            onDismiss = {
                viewModel.clearModelStatusMessage()
                showModelManager = false
            }
        )
    }

    selectedComicForSheet?.let { comic ->
        ModalBottomSheet(
            onDismissRequest = { selectedComicIdForSheet = null },
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = Spacing.l)
                    .padding(bottom = Spacing.xxl),
                verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)
            ) {
                Text(
                    text = comic.title,
                    modifier = Modifier.padding(horizontal = Spacing.xs, vertical = Spacing.s),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleLarge
                )

                val completedLabel = if (comic.isCompleted) "Mark as unread" else "Mark as completed"
                val completedSupporting = if (comic.isCompleted) {
                    "Restores full-color cover thumbnail"
                } else {
                    "Grays out cover thumbnail on your shelf"
                }
                SegmentedListItem(
                    onClick = {
                        viewModel.toggleComicCompleted(comic)
                        selectedComicIdForSheet = null
                    },
                    shapes = ListItemDefaults.segmentedShapes(index = 0, count = 5),
                    colors = ListItemDefaults.segmentedColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    ),
                    leadingContent = {
                        Icon(
                            imageVector = if (comic.isCompleted) {
                                Icons.Rounded.RadioButtonUnchecked
                            } else {
                                Icons.Rounded.CheckCircle
                            },
                            contentDescription = null
                        )
                    },
                    supportingContent = { Text(completedSupporting) }
                ) {
                    Text(completedLabel)
                }

                val modeLabel = if (comic.readingMode == ReadingMode.WEBTOON) {
                    "Switch to Paged mode"
                } else {
                    "Switch to Webtoon mode"
                }
                val modeSupporting = if (comic.readingMode == ReadingMode.WEBTOON) {
                    "Single-page view with guided bubble zoom"
                } else {
                    "Continuous vertical strip scroll"
                }
                SegmentedListItem(
                    onClick = {
                        viewModel.toggleReadingMode(comic)
                        selectedComicIdForSheet = null
                    },
                    shapes = ListItemDefaults.segmentedShapes(index = 1, count = 5),
                    colors = ListItemDefaults.segmentedColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    ),
                    leadingContent = {
                        Icon(
                            imageVector = if (comic.readingMode == ReadingMode.WEBTOON) {
                                Icons.AutoMirrored.Rounded.MenuBook
                            } else {
                                Icons.Rounded.ViewDay
                            },
                            contentDescription = null
                        )
                    },
                    supportingContent = { Text(modeSupporting) }
                ) {
                    Text(modeLabel)
                }

                val switchLabel = if (comic.readingDirection == ReadingDirection.LTR) {
                    "Switch to Manga (RTL)"
                } else {
                    "Switch to Western (LTR)"
                }
                SegmentedListItem(
                    onClick = {
                        viewModel.toggleReadingDirection(comic)
                        selectedComicIdForSheet = null
                    },
                    shapes = ListItemDefaults.segmentedShapes(index = 2, count = 5),
                    colors = ListItemDefaults.segmentedColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    ),
                    leadingContent = {
                        Icon(
                            imageVector = Icons.Rounded.SwapHoriz,
                            contentDescription = null
                        )
                    },
                    supportingContent = { Text("Re-sorts detected bubbles immediately") }
                ) {
                    Text(switchLabel)
                }

                SegmentedListItem(
                    onClick = {
                        viewModel.reindexComic(comic.id)
                        selectedComicIdForSheet = null
                    },
                    shapes = ListItemDefaults.segmentedShapes(index = 3, count = 5),
                    colors = ListItemDefaults.segmentedColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    ),
                    leadingContent = {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = null
                        )
                    },
                    supportingContent = { Text("Re-run active detector across all pages") }
                ) {
                    Text("Re-index bubbles")
                }

                SegmentedListItem(
                    onClick = {
                        comicIdPendingDelete = comic.id
                        selectedComicIdForSheet = null
                    },
                    shapes = ListItemDefaults.segmentedShapes(index = 4, count = 5),
                    colors = ListItemDefaults.segmentedColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.error,
                        leadingContentColor = MaterialTheme.colorScheme.error
                    ),
                    leadingContent = {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = null
                        )
                    },
                    supportingContent = { Text("Remove comic file and bubble cache") }
                ) {
                    Text("Delete comic")
                }
            }
        }
    }

    selectedRunForSheet?.let { run ->
        val isRunExpanded = run.runKey in expandedRunKeys
        ModalBottomSheet(
            onDismissRequest = { selectedRunKeyForSheet = null },
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = Spacing.l)
                    .padding(bottom = Spacing.xxl),
                verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)
            ) {
                Text(
                    text = run.title,
                    modifier = Modifier.padding(horizontal = Spacing.xs, vertical = Spacing.s),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleLarge
                )

                SegmentedListItem(
                    onClick = {
                        expandedRunKeys = if (isRunExpanded) {
                            expandedRunKeys - run.runKey
                        } else {
                            expandedRunKeys + run.runKey
                        }
                        selectedRunKeyForSheet = null
                    },
                    shapes = ListItemDefaults.segmentedShapes(index = 0, count = 2),
                    colors = ListItemDefaults.segmentedColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    ),
                    leadingContent = {
                        Icon(
                            imageVector = if (isRunExpanded) {
                                Icons.Rounded.ExpandLess
                            } else {
                                Icons.Rounded.ExpandMore
                            },
                            contentDescription = null
                        )
                    },
                    supportingContent = {
                        Text("${run.totalCount} issues (${run.issueRangeLabel})")
                    }
                ) {
                    Text(if (isRunExpanded) "Collapse run" else "Expand run")
                }

                val markAllCompleted = !run.isFullyCompleted
                SegmentedListItem(
                    onClick = {
                        viewModel.setRunCompleted(
                            runTitle = run.title,
                            comics = run.issues.map { it.comic },
                            isCompleted = markAllCompleted
                        )
                        selectedRunKeyForSheet = null
                    },
                    shapes = ListItemDefaults.segmentedShapes(index = 1, count = 2),
                    colors = ListItemDefaults.segmentedColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    ),
                    leadingContent = {
                        Icon(
                            imageVector = if (markAllCompleted) {
                                Icons.Rounded.CheckCircle
                            } else {
                                Icons.Rounded.RadioButtonUnchecked
                            },
                            contentDescription = null
                        )
                    },
                    supportingContent = {
                        Text(
                            if (markAllCompleted) {
                                "Grays out all ${run.totalCount} thumbnails in this run"
                            } else {
                                "Restores full-color thumbnails for all ${run.totalCount} issues"
                            }
                        )
                    }
                ) {
                    Text(
                        if (markAllCompleted) {
                            "Mark run as completed"
                        } else {
                            "Mark run as unread"
                        }
                    )
                }
            }
        }
    }

    comicPendingDelete?.let { comic ->
        AlertDialog(
            onDismissRequest = { comicIdPendingDelete = null },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.deleteComic(comic)
                        comicIdPendingDelete = null
                    },
                    shapes = ButtonDefaults.shapes(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { comicIdPendingDelete = null },
                    shapes = ButtonDefaults.shapes()
                ) {
                    Text("Cancel")
                }
            },
            title = { Text("Delete comic?") },
            text = {
                Text("Remove \"${comic.title}\" and all indexed bubble data from this device.")
            }
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ComicShelfGrid(
    entries: List<LibraryShelfEntry>,
    expandedRunKeys: Set<String>,
    heroComic: ComicEntity?,
    queueSummary: QueueSummary?,
    queuePositions: Map<Long, Int>,
    selectedFilter: LibraryFilter,
    onSelectFilter: (LibraryFilter) -> Unit,
    columns: Int,
    sideMargin: Dp,
    bottomContentPadding: Dp,
    gridState: LazyGridState,
    selectedComicId: Long?,
    onComicClick: (ComicEntity) -> Unit,
    onToggleRunExpanded: (String) -> Unit,
    onRunLongClick: (LibraryShelfEntry.Run) -> Unit,
    onToggleCompleted: (ComicEntity) -> Unit,
    onHeroReadClick: (ComicEntity) -> Unit,
    onComicLongClick: (ComicEntity) -> Unit,
    modifier: Modifier = Modifier
) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        modifier = modifier,
        state = gridState,
        contentPadding = PaddingValues(
            start = sideMargin,
            top = Spacing.m,
            end = sideMargin,
            bottom = bottomContentPadding
        ),
        verticalArrangement = Arrangement.spacedBy(Spacing.l),
        horizontalArrangement = Arrangement.spacedBy(Spacing.l)
    ) {
        if (heroComic != null && selectedComicId == null) {
            item(
                key = "hero_continue_reading",
                span = { GridItemSpan(maxLineSpan) },
                contentType = "hero"
            ) {
                ContinueReadingHeroCard(
                    comic = heroComic,
                    onReadClick = { onHeroReadClick(heroComic) }
                )
            }
        }

        if (queueSummary != null) {
            item(
                key = "sequential_queue_banner",
                span = { GridItemSpan(maxLineSpan) },
                contentType = "queue_banner"
            ) {
                SequentialQueueStatusBanner(queueSummary = queueSummary)
            }
        }

        item(
            key = "library_filter_group",
            span = { GridItemSpan(maxLineSpan) },
            contentType = "filter_group"
        ) {
            LibraryFilterGroup(
                selected = selectedFilter,
                onSelect = onSelectFilter
            )
        }

        if (entries.isEmpty()) {
            item(
                key = "filter_empty",
                span = { GridItemSpan(maxLineSpan) },
                contentType = "filter_empty"
            ) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainerLow
                ) {
                    Text(
                        text = "No ${selectedFilter.label.lowercase(Locale.ROOT)} issues on your shelf yet.",
                        modifier = Modifier.padding(Spacing.xl),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        } else {
            entries.forEach { entry ->
                when (entry) {
                    is LibraryShelfEntry.Single -> {
                        item(
                            key = entry.stableKey,
                            span = { GridItemSpan(1) },
                            contentType = "comic_card"
                        ) {
                            val spatialSpec = MaterialTheme.motionScheme.defaultSpatialSpec<IntOffset>()
                            ComicLibraryCard(
                                comic = entry.comic,
                                queuePosition = queuePositions[entry.comic.id],
                                selected = selectedComicId == entry.comic.id,
                                onClick = { onComicClick(entry.comic) },
                                onLongClick = { onComicLongClick(entry.comic) },
                                modifier = Modifier.animateItem(placementSpec = spatialSpec)
                            )
                        }
                    }

                    is LibraryShelfEntry.Run -> {
                        if (entry.runKey in expandedRunKeys) {
                            item(
                                key = "${entry.stableKey}_header",
                                span = { GridItemSpan(maxLineSpan) },
                                contentType = "expanded_run_header"
                            ) {
                                val spatialSpec = MaterialTheme.motionScheme.defaultSpatialSpec<IntOffset>()
                                ExpandedComicRunHeader(
                                    run = entry,
                                    onCollapse = { onToggleRunExpanded(entry.runKey) },
                                    onRunLongClick = { onRunLongClick(entry) },
                                    modifier = Modifier.animateItem(placementSpec = spatialSpec)
                                )
                            }

                            itemsIndexed(
                                items = entry.issues,
                                key = { _, issue -> "${entry.stableKey}_issue_${issue.comic.id}" },
                                span = { _, _ -> GridItemSpan(maxLineSpan) },
                                contentType = { _, _ -> "expanded_run_issue" }
                            ) { index, issue ->
                                val spatialSpec = MaterialTheme.motionScheme.defaultSpatialSpec<IntOffset>()
                                val topCorner = if (index == 0) 16.dp else 8.dp
                                val bottomCorner = if (index == entry.issues.lastIndex) 16.dp else 8.dp
                                val itemShape = RoundedCornerShape(
                                    topStart = topCorner,
                                    topEnd = topCorner,
                                    bottomEnd = bottomCorner,
                                    bottomStart = bottomCorner
                                )
                                RunIssueRow(
                                    issue = issue,
                                    shape = itemShape,
                                    queuePosition = queuePositions[issue.comic.id],
                                    selected = selectedComicId == issue.comic.id,
                                    onClick = { onComicClick(issue.comic) },
                                    onLongClick = { onComicLongClick(issue.comic) },
                                    onToggleCompleted = { onToggleCompleted(issue.comic) },
                                    modifier = Modifier.animateItem(placementSpec = spatialSpec)
                                )
                            }
                        } else {
                            item(
                                key = entry.stableKey,
                                span = { GridItemSpan(1) },
                                contentType = "run_card"
                            ) {
                                val spatialSpec = MaterialTheme.motionScheme.defaultSpatialSpec<IntOffset>()
                                ComicRunCard(
                                    run = entry,
                                    onClick = { onToggleRunExpanded(entry.runKey) },
                                    onLongClick = { onRunLongClick(entry) },
                                    modifier = Modifier.animateItem(placementSpec = spatialSpec)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ComicRunCard(
    run: LibraryShelfEntry.Run,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val activeProcessingCount = run.issues.count {
        it.comic.processingStatus == ProcessingStatus.PROCESSING ||
            it.comic.processingStatus == ProcessingStatus.QUEUED
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.m)
                .height(4.dp)
                .clip(RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.s)
                .height(4.dp)
                .clip(RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
        )

        Card(
            modifier = Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.large)
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = onLongClick
                ),
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                contentColor = MaterialTheme.colorScheme.onSurface
            )
        ) {
            Column {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(0.72f)
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                ) {
                    ComicCoverArt(
                        comic = run.coverComic,
                        grayscale = run.isFullyCompleted
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.TopStart)
                            .padding(Spacing.s),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            modifier = Modifier.weight(1f, fill = false),
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.inverseSurface,
                            contentColor = MaterialTheme.colorScheme.inverseOnSurface
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = Spacing.s, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.CollectionsBookmark,
                                    contentDescription = null,
                                    modifier = Modifier.size(12.dp)
                                )
                                Text(
                                    text = "${run.totalCount} issues",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = monoSmallStyle()
                                )
                            }
                        }

                        if (run.isFullyCompleted || run.completedCount > 0) {
                            Spacer(Modifier.width(Spacing.xs))
                        }

                        if (run.isFullyCompleted) {
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = Spacing.s, vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.CheckCircle,
                                        contentDescription = "Completed",
                                        modifier = Modifier.size(13.dp)
                                    )
                                    Text(
                                        text = "Done",
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.labelSmallEmphasized
                                    )
                                }
                            }
                        } else if (run.completedCount > 0) {
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                            ) {
                                Text(
                                    text = "${run.completedCount}/${run.totalCount}",
                                    modifier = Modifier.padding(horizontal = Spacing.s, vertical = 2.dp),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = monoSmallStyle()
                                )
                            }
                        }
                    }

                    Surface(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(Spacing.s),
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurface
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ExpandMore,
                            contentDescription = "Expand ${run.title}",
                            modifier = Modifier
                                .padding(Spacing.xs)
                                .size(16.dp)
                        )
                    }
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.m, vertical = Spacing.m),
                    verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                ) {
                    Text(
                        text = run.title,
                        color = if (run.isFullyCompleted) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleSmallEmphasized
                    )

                    val subtitle = when {
                        activeProcessingCount > 0 -> "${run.issueRangeLabel} • $activeProcessingCount indexing"
                        run.isFullyCompleted -> "${run.issueRangeLabel} • Completed"
                        run.completedCount > 0 -> "${run.issueRangeLabel} • ${run.completedCount}/${run.totalCount} read"
                        else -> run.issueRangeLabel
                    }
                    Text(
                        text = subtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = monoSmallStyle()
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ExpandedComicRunHeader(
    run: LibraryShelfEntry.Run,
    onCollapse: () -> Unit,
    onRunLongClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.extraLarge)
                .combinedClickable(
                    onClick = onCollapse,
                    onLongClick = onRunLongClick
                )
                .padding(horizontal = Spacing.m, vertical = Spacing.s),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.m)
        ) {
            Box(
                modifier = Modifier
                    .width(42.dp)
                    .aspectRatio(0.72f)
                    .clip(MaterialTheme.shapes.small)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            ) {
                ComicCoverArt(
                    comic = run.coverComic,
                    grayscale = run.isFullyCompleted
                )
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = run.title,
                    color = if (run.isFullyCompleted) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleMediumEmphasized
                )
                Text(
                    text = "${run.totalCount} issues (${run.issueRangeLabel}) • ${run.completedCount}/${run.totalCount} completed",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = monoSmallStyle()
                )
            }

            IconButton(
                onClick = onCollapse,
                modifier = Modifier.size(48.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.ExpandLess,
                    contentDescription = "Collapse ${run.title}"
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun RunIssueRow(
    issue: RunIssueItem,
    shape: RoundedCornerShape,
    queuePosition: Int?,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onToggleCompleted: () -> Unit,
    modifier: Modifier = Modifier
) {
    val comic = issue.comic
    val containerColor = when {
        selected -> MaterialTheme.colorScheme.secondaryContainer
        comic.isCompleted -> MaterialTheme.colorScheme.surfaceContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val primaryTextColor = when {
        selected -> MaterialTheme.colorScheme.onSecondaryContainer
        comic.isCompleted -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.onSurface
    }
    val secondaryTextColor = if (selected) {
        MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f)
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick
            ),
        shape = shape,
        color = containerColor,
        contentColor = primaryTextColor
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = Spacing.m,
                    top = Spacing.s,
                    end = Spacing.xs,
                    bottom = Spacing.s
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.m)
        ) {
            Box(
                modifier = Modifier
                    .width(50.dp)
                    .aspectRatio(0.72f)
                    .clip(MaterialTheme.shapes.small)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            ) {
                ComicCoverArt(
                    comic = comic,
                    grayscale = comic.isCompleted
                )
                if (comic.isCompleted) {
                    Surface(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(3.dp),
                        shape = MaterialTheme.shapes.extraSmall,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = "Completed",
                            modifier = Modifier
                                .padding(2.dp)
                                .size(14.dp)
                        )
                    }
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(Spacing.xs)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.s)
                ) {
                    Surface(
                        shape = MaterialTheme.shapes.extraSmall,
                        color = if (comic.isCompleted) {
                            MaterialTheme.colorScheme.surfaceContainerHighest
                        } else {
                            MaterialTheme.colorScheme.primaryContainer
                        },
                        contentColor = if (comic.isCompleted) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        }
                    ) {
                        Text(
                            text = issue.parsed.issueLabel,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            style = monoSmallStyle()
                        )
                    }

                    Text(
                        text = comic.title,
                        modifier = Modifier.weight(1f),
                        color = primaryTextColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMediumEmphasized
                    )
                }

                if (comic.processingStatus == ProcessingStatus.PROCESSING && comic.pageCount > 0) {
                    val fraction = (comic.processedPages.toFloat() / comic.pageCount.toFloat())
                        .coerceIn(0f, 1f)
                    LinearWavyProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = "Indexing ${comic.processedPages}/${comic.pageCount}",
                        color = secondaryTextColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = monoSmallStyle()
                    )
                } else {
                    val modeTag = if (comic.readingMode == ReadingMode.WEBTOON) " • Webtoon" else ""
                    val meta = when {
                        comic.processingStatus == ProcessingStatus.QUEUED ->
                            "Queue #${queuePosition ?: 1} • ${comic.pageCount} pages"
                        comic.processingStatus == ProcessingStatus.FAILED ->
                            "Indexing failed • Hold to retry"
                        comic.isCompleted ->
                            "Completed • ${comic.pageCount} pages$modeTag"
                        comic.lastReadPage > 0 ->
                            "P.${comic.lastReadPage + 1} / ${comic.pageCount} • ${comic.format}$modeTag"
                        else ->
                            "${comic.pageCount} pages • ${comic.format}$modeTag"
                    }
                    Text(
                        text = meta,
                        color = secondaryTextColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = monoSmallStyle()
                    )
                }
            }

            IconButton(
                onClick = onToggleCompleted,
                modifier = Modifier.size(48.dp)
            ) {
                Icon(
                    imageVector = if (comic.isCompleted) {
                        Icons.Rounded.CheckCircle
                    } else {
                        Icons.Rounded.RadioButtonUnchecked
                    },
                    contentDescription = if (comic.isCompleted) {
                        "Mark ${comic.title} as unread"
                    } else {
                        "Mark ${comic.title} as completed"
                    },
                    tint = when {
                        comic.isCompleted && selected -> MaterialTheme.colorScheme.onSecondaryContainer
                        comic.isCompleted -> MaterialTheme.colorScheme.primary
                        else -> secondaryTextColor
                    }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SequentialQueueStatusBanner(queueSummary: QueueSummary) {
    val active = queueSummary.activeComic
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(Spacing.l),
            verticalArrangement = Arrangement.spacedBy(Spacing.m)
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(Spacing.s)
            ) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = Spacing.m, vertical = Spacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Schedule,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = if (queueSummary.waitingCount > 0) {
                                "1 active • ${queueSummary.waitingCount} queued"
                            } else {
                                "Sequential queue"
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelMediumEmphasized
                        )
                    }
                }

                Text(
                    text = active.title,
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleSmallEmphasized
                )
            }

            if (active.processingStatus == ProcessingStatus.PROCESSING && active.pageCount > 0) {
                val fraction = (active.processedPages.toFloat() / active.pageCount.toFloat())
                    .coerceIn(0f, 1f)
                LinearWavyProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth()
                )
            } else {
                LinearWavyProgressIndicator(
                    modifier = Modifier.fillMaxWidth()
                )
            }

            val etaLabel = ComicQueuePlanner.formatEtaDuration(queueSummary.totalRemainingSeconds)
            val statusLine = buildString {
                if (active.processingStatus == ProcessingStatus.PROCESSING) {
                    append("Indexing page ${active.processedPages}/${active.pageCount}")
                } else {
                    append("Preparing ${active.pageCount} pages")
                }
                if (queueSummary.waitingCount > 0) {
                    append(" • $etaLabel queue ETA")
                } else {
                    append(" • $etaLabel")
                }
            }
            Text(
                text = statusLine,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = monoSmallStyle()
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun LibraryFilterGroup(
    selected: LibraryFilter,
    onSelect: (LibraryFilter) -> Unit
) {
    val entries = LibraryFilter.entries
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)
    ) {
        entries.forEachIndexed { index, filter ->
            val shapes = when (index) {
                0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                entries.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
            }
            ToggleButton(
                checked = selected == filter,
                onCheckedChange = { if (it) onSelect(filter) },
                modifier = Modifier
                    .weight(1f)
                    .semantics { role = Role.RadioButton },
                shapes = shapes
            ) {
                Text(
                    text = filter.label,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ContinueReadingHeroCard(
    comic: ComicEntity,
    onReadClick: () -> Unit
) {
    Card(
        onClick = onReadClick,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(Spacing.l),
            horizontalArrangement = Arrangement.spacedBy(Spacing.l),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .width(96.dp)
                    .aspectRatio(0.7f)
                    .clip(MaterialTheme.shapes.large)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            ) {
                ComicCoverArt(comic = comic)
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(Spacing.s)
            ) {
                Text(
                    text = if (comic.lastReadPage > 0) "Continue reading" else "Ready to read",
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.labelLargeEmphasized
                )
                Text(
                    text = comic.title,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleLarge
                )
                val modeTag = if (comic.readingMode == ReadingMode.WEBTOON) " • WEBTOON" else ""
                Text(
                    text = "Page ${comic.lastReadPage + 1} / ${comic.pageCount} • ${comic.format} • ${comic.readingDirection.name}$modeTag",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = monoSmallStyle()
                )
                Button(
                    onClick = onReadClick,
                    shapes = ButtonDefaults.shapes()
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.MenuBook,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(Spacing.s))
                    Text(if (comic.lastReadPage > 0) "Resume" else "Read now")
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ExpandedComicDetailPane(
    comic: ComicEntity?,
    queuePosition: Int?,
    bottomContentPadding: Dp,
    onRead: (ComicEntity) -> Unit,
    onToggleCompleted: (ComicEntity) -> Unit,
    onToggleReadingMode: (ComicEntity) -> Unit,
    onToggleDirection: (ComicEntity) -> Unit,
    onReindex: (ComicEntity) -> Unit,
    onDelete: (ComicEntity) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        if (comic == null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(Spacing.xl),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "Select an issue to inspect details",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodyLarge
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(
                        start = Spacing.xl,
                        top = Spacing.xl,
                        end = Spacing.xl,
                        bottom = bottomContentPadding
                    ),
                verticalArrangement = Arrangement.spacedBy(Spacing.l)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(0.75f)
                        .clip(MaterialTheme.shapes.large)
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                ) {
                    ComicCoverArt(
                        comic = comic,
                        grayscale = comic.isCompleted
                    )
                    if (comic.isCompleted) {
                        Surface(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(Spacing.m),
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                        ) {
                            Row(
                                modifier = Modifier.padding(
                                    horizontal = Spacing.s,
                                    vertical = Spacing.xs
                                ),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.CheckCircle,
                                    contentDescription = "Completed",
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = "Completed",
                                    style = MaterialTheme.typography.labelMediumEmphasized
                                )
                            }
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    Text(
                        text = comic.title,
                        style = MaterialTheme.typography.headlineSmall
                    )
                    val modeLabel = if (comic.readingMode == ReadingMode.WEBTOON) "WEBTOON" else "PAGED"
                    val completedTag = if (comic.isCompleted) " • COMPLETED" else ""
                    Text(
                        text = "${comic.pageCount} pages • ${comic.format} • ${comic.readingDirection.name} • $modeLabel$completedTag",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = monoLabelStyle()
                    )
                }

                if (comic.processingStatus == ProcessingStatus.PROCESSING && comic.pageCount > 0) {
                    val progress = (comic.processedPages.toFloat() / comic.pageCount.toFloat())
                        .coerceIn(0f, 1f)
                    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                        LinearWavyProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            text = "Indexing ${comic.processedPages}/${comic.pageCount} • ${ComicQueuePlanner.formatEtaDuration(comic.estimatedSecondsRemaining)}",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = monoSmallStyle()
                        )
                    }
                } else if (comic.processingStatus == ProcessingStatus.QUEUED) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurface
                    ) {
                        Row(
                            modifier = Modifier.padding(
                                horizontal = Spacing.m,
                                vertical = Spacing.s
                            ),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Spacing.s)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Schedule,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = "Waiting in queue • #${queuePosition ?: 1}",
                                style = MaterialTheme.typography.labelMediumEmphasized
                            )
                        }
                    }
                } else if (comic.processingStatus == ProcessingStatus.FAILED) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer
                    ) {
                        Row(
                            modifier = Modifier.padding(
                                horizontal = Spacing.m,
                                vertical = Spacing.s
                            ),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Spacing.s)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ErrorOutline,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = "Indexing failed. Tap Re-index below to retry.",
                                style = MaterialTheme.typography.labelMediumEmphasized
                            )
                        }
                    }
                }

                Button(
                    onClick = { onRead(comic) },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth(),
                    enabled = comic.processingStatus == ProcessingStatus.READY
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.MenuBook,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(Spacing.s))
                    Text(
                        when {
                            comic.isCompleted -> "Read again"
                            comic.lastReadPage > 0 -> "Resume reading"
                            else -> "Open reader"
                        }
                    )
                }

                FilledTonalButton(
                    onClick = { onToggleCompleted(comic) },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        imageVector = if (comic.isCompleted) {
                            Icons.Rounded.RadioButtonUnchecked
                        } else {
                            Icons.Rounded.CheckCircle
                        },
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(Spacing.s))
                    Text(if (comic.isCompleted) "Mark as unread" else "Mark as completed")
                }

                FilledTonalButton(
                    onClick = { onToggleReadingMode(comic) },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        imageVector = if (comic.readingMode == ReadingMode.WEBTOON) {
                            Icons.AutoMirrored.Rounded.MenuBook
                        } else {
                            Icons.Rounded.ViewDay
                        },
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(Spacing.s))
                    Text(
                        if (comic.readingMode == ReadingMode.WEBTOON) {
                            "Switch to Paged mode"
                        } else {
                            "Switch to Webtoon mode"
                        }
                    )
                }

                FilledTonalButton(
                    onClick = { onToggleDirection(comic) },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SwapHoriz,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(Spacing.s))
                    Text(
                        if (comic.readingDirection == ReadingDirection.LTR) {
                            "Switch to Manga RTL"
                        } else {
                            "Switch to Western LTR"
                        }
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.s)
                ) {
                    OutlinedButton(
                        onClick = { onReindex(comic) },
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Re-index")
                    }
                    OutlinedButton(
                        onClick = { onDelete(comic) },
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        )
                    ) {
                        Text("Delete")
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ModelStatusPill(
    modelUiState: ModelUiState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val containerColor = if (modelUiState.isYoloActive) {
        MaterialTheme.colorScheme.tertiaryContainer
    } else {
        MaterialTheme.colorScheme.secondaryContainer
    }
    val contentColor = if (modelUiState.isYoloActive) {
        MaterialTheme.colorScheme.onTertiaryContainer
    } else {
        MaterialTheme.colorScheme.onSecondaryContainer
    }

    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = MaterialTheme.shapes.extraLarge,
        color = containerColor,
        contentColor = contentColor
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Spacing.m, vertical = Spacing.s),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
        ) {
            Icon(
                imageVector = if (modelUiState.isYoloActive) {
                    Icons.Rounded.AutoAwesome
                } else {
                    Icons.Rounded.Tune
                },
                contentDescription = "AI Model Manager",
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = if (modelUiState.isYoloActive) "YOLOv8" else "CV mode",
                maxLines = 1,
                style = MaterialTheme.typography.labelMediumEmphasized
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ComicLibraryCard(
    comic: ComicEntity,
    queuePosition: Int?,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cardContainer = if (selected) {
        MaterialTheme.colorScheme.secondaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    val cardContent = if (selected) {
        MaterialTheme.colorScheme.onSecondaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val cardSecondaryContent = if (selected) {
        MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f)
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick
            ),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = cardContainer,
            contentColor = cardContent
        )
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(0.72f)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            ) {
                ComicCoverArt(
                    comic = comic,
                    grayscale = comic.isCompleted
                )

                Surface(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(Spacing.s),
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.inverseSurface,
                    contentColor = MaterialTheme.colorScheme.inverseOnSurface
                ) {
                    Text(
                        text = comic.format,
                        modifier = Modifier.padding(horizontal = Spacing.s, vertical = 2.dp),
                        style = monoSmallStyle()
                    )
                }

                Surface(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(Spacing.s),
                    shape = MaterialTheme.shapes.small,
                    color = when {
                        comic.isCompleted -> MaterialTheme.colorScheme.surfaceContainerHigh
                        comic.readingDirection == ReadingDirection.RTL -> MaterialTheme.colorScheme.tertiaryContainer
                        else -> MaterialTheme.colorScheme.primaryContainer
                    },
                    contentColor = when {
                        comic.isCompleted -> MaterialTheme.colorScheme.onSurfaceVariant
                        comic.readingDirection == ReadingDirection.RTL -> MaterialTheme.colorScheme.onTertiaryContainer
                        else -> MaterialTheme.colorScheme.onPrimaryContainer
                    }
                ) {
                    Text(
                        text = comic.readingDirection.name,
                        modifier = Modifier.padding(horizontal = Spacing.s, vertical = 2.dp),
                        style = MaterialTheme.typography.labelSmallEmphasized
                    )
                }

                if (comic.isCompleted && comic.processingStatus == ProcessingStatus.READY) {
                    Surface(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(Spacing.s),
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = Spacing.s, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CheckCircle,
                                contentDescription = "Completed",
                                modifier = Modifier.size(13.dp)
                            )
                            Text(
                                text = "Done",
                                style = MaterialTheme.typography.labelSmallEmphasized
                            )
                        }
                    }
                }

                when (comic.processingStatus) {
                    ProcessingStatus.PROCESSING -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.6f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(Spacing.m),
                                shape = MaterialTheme.shapes.large,
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                contentColor = MaterialTheme.colorScheme.onSurface
                            ) {
                                Column(
                                    modifier = Modifier.padding(Spacing.m),
                                    verticalArrangement = Arrangement.spacedBy(Spacing.s)
                                ) {
                                    if (comic.pageCount > 0) {
                                        val fraction = (comic.processedPages.toFloat() / comic.pageCount.toFloat())
                                            .coerceIn(0f, 1f)
                                        LinearWavyProgressIndicator(
                                            progress = { fraction },
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        Text(
                                            text = "${comic.processedPages}/${comic.pageCount} • ${ComicQueuePlanner.formatEtaDuration(comic.estimatedSecondsRemaining)}",
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            style = monoSmallStyle()
                                        )
                                    } else {
                                        LinearWavyProgressIndicator(
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        Text(
                                            text = "Indexing",
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            style = MaterialTheme.typography.labelSmallEmphasized
                                        )
                                    }
                                }
                            }
                        }
                    }

                    ProcessingStatus.QUEUED -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.55f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Surface(
                                modifier = Modifier.padding(Spacing.m),
                                shape = MaterialTheme.shapes.medium,
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                contentColor = MaterialTheme.colorScheme.onSurface
                            ) {
                                Row(
                                    modifier = Modifier.padding(
                                        horizontal = Spacing.m,
                                        vertical = Spacing.s
                                    ),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Schedule,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = "Queue #${queuePosition ?: 1}",
                                        style = MaterialTheme.typography.labelMediumEmphasized
                                    )
                                }
                            }
                        }
                    }

                    ProcessingStatus.FAILED -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.65f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Surface(
                                modifier = Modifier.padding(Spacing.m),
                                shape = MaterialTheme.shapes.medium,
                                color = MaterialTheme.colorScheme.errorContainer,
                                contentColor = MaterialTheme.colorScheme.onErrorContainer
                            ) {
                                Text(
                                    text = "Hold to retry",
                                    modifier = Modifier.padding(
                                        horizontal = Spacing.m,
                                        vertical = Spacing.s
                                    ),
                                    textAlign = TextAlign.Center,
                                    style = MaterialTheme.typography.labelMediumEmphasized
                                )
                            }
                        }
                    }

                    ProcessingStatus.READY -> Unit
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.m, vertical = Spacing.m),
                verticalArrangement = Arrangement.spacedBy(Spacing.xs)
            ) {
                Text(
                    text = comic.title,
                    color = if (comic.isCompleted && !selected) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        cardContent
                    },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleSmallEmphasized
                )
                val baseProgress = when {
                    comic.isCompleted -> "Completed"
                    comic.lastReadPage > 0 -> "P.${comic.lastReadPage + 1} / ${comic.pageCount}"
                    else -> "${comic.pageCount} pages"
                }
                val progressLabel = if (comic.readingMode == ReadingMode.WEBTOON) {
                    "$baseProgress • Webtoon"
                } else {
                    baseProgress
                }
                Text(
                    text = progressLabel,
                    color = cardSecondaryContent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = monoSmallStyle()
                )
            }
        }
    }
}

@Composable
private fun ComicCoverArt(
    comic: ComicEntity,
    grayscale: Boolean = false
) {
    var loadFailed by remember(comic.coverImagePath) { mutableStateOf(false) }

    if (comic.coverImagePath.isNotBlank() && !loadFailed) {
        val coverModel = remember(comic.coverImagePath) { File(comic.coverImagePath) }
        AsyncImage(
            model = coverModel,
            contentDescription = comic.title,
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop,
            colorFilter = if (grayscale) CompletedCoverColorFilter else null,
            onError = { loadFailed = true }
        )
    } else {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    if (grayscale) {
                        MaterialTheme.colorScheme.surfaceContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHighest
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.AutoStories,
                contentDescription = null,
                modifier = Modifier.size(40.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun EmptyLibraryPlaceholder(
    onImportClick: () -> Unit,
    bottomInset: Dp = 0.dp,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(
                start = Spacing.xxl,
                top = Spacing.xxl,
                end = Spacing.xxl,
                bottom = Spacing.xxl + bottomInset
            ),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Surface(
            modifier = Modifier.size(96.dp),
            shape = MaterialShapes.Cookie9Sided.toShape(),
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Rounded.AutoStories,
                    contentDescription = null,
                    modifier = Modifier.size(44.dp)
                )
            }
        }
        Spacer(Modifier.height(Spacing.xl))
        Text(
            text = "Your offline comic shelf",
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.headlineMedium
        )
        Spacer(Modifier.height(Spacing.s))
        Text(
            text = "Import one or more .cbz, .cbr, or .pdf issues. Comics are queued sequentially 100% on-device so your processor stays cool.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyLarge
        )
        Spacer(Modifier.height(Spacing.xl))
        Button(
            onClick = onImportClick,
            shapes = ButtonDefaults.shapes()
        ) {
            Icon(
                imageVector = Icons.Rounded.Add,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(Spacing.s))
            Text("Import comics")
        }
    }
}
