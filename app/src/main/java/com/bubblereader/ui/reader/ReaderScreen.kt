package com.bubblereader.ui.reader

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.NavigateBefore
import androidx.compose.material.icons.automirrored.rounded.NavigateNext
import androidx.compose.material.icons.rounded.FitScreen
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.ViewDay
import androidx.compose.material.icons.rounded.ZoomIn
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bubblereader.LocalVolumeKeyController
import com.bubblereader.VolumeKeyListener
import com.bubblereader.data.model.ReadingMode
import com.bubblereader.ui.theme.Spacing
import com.bubblereader.ui.theme.monoLabelStyle
import com.bubblereader.ui.theme.monoSmallStyle
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableSharedFlow

private val WEBTOON_PADDING_OPTIONS: List<Pair<Float, String>> = listOf(
    0.0f to "0%",
    0.08f to "8%",
    0.16f to "16%",
    0.24f to "24%",
)

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ReaderScreen(
    viewModel: ReaderViewModel,
    onNavigateBack: () -> Unit,
) {
    val comic by viewModel.comic.collectAsStateWithLifecycle()
    val bubblesByPage by viewModel.bubblesByPage.collectAsStateWithLifecycle()
    val currentPage by viewModel.currentPage.collectAsStateWithLifecycle()
    val activeBubbleIndex by viewModel.activeBubbleIndex.collectAsStateWithLifecycle()
    val readingMode by viewModel.readingMode.collectAsStateWithLifecycle()
    val webtoonSidePadding by viewModel.webtoonSidePaddingFraction.collectAsStateWithLifecycle()
    val webtoonPageGapEnabled by viewModel.webtoonPageGapEnabled.collectAsStateWithLifecycle()
    val pageDimensionsByPage by viewModel.pageDimensionsByPage.collectAsStateWithLifecycle()
    val webtoonJumpRequest by viewModel.webtoonJumpRequest.collectAsStateWithLifecycle()
    val bubbleZoomEnabled by viewModel.bubbleZoomEnabled.collectAsStateWithLifecycle()
    val preferredMagnification by viewModel.preferredMagnification.collectAsStateWithLifecycle()
    val hudVisible by viewModel.hudVisible.collectAsStateWithLifecycle()
    val currentPageBitmap by viewModel.currentPageBitmap.collectAsStateWithLifecycle()
    val pageEdgeColors by viewModel.pageEdgeColors.collectAsStateWithLifecycle()
    val isPageLoading by viewModel.isPageLoading.collectAsStateWithLifecycle()

    val pageBubbles = bubblesByPage[currentPage] ?: emptyList()
    val activeBubble = if (bubbleZoomEnabled && activeBubbleIndex in pageBubbles.indices) {
        pageBubbles[activeBubbleIndex]
    } else {
        null
    }

    val webtoonBeatCommands = remember {
        MutableSharedFlow<WebtoonBeatCommand>(extraBufferCapacity = 4)
    }
    var webtoonZoomScale by remember { mutableFloatStateOf(1f) }

    val motionScheme = MaterialTheme.motionScheme
    val fallbackBgColor = MaterialTheme.colorScheme.surfaceContainerLowest
    val targetTopColor = remember(pageEdgeColors, fallbackBgColor) {
        pageEdgeColors?.let { Color(it.topColorArgb) } ?: fallbackBgColor
    }
    val targetBottomColor = remember(pageEdgeColors, fallbackBgColor) {
        pageEdgeColors?.let { Color(it.bottomColorArgb) } ?: fallbackBgColor
    }
    val animatedTopColor by animateColorAsState(
        targetValue = targetTopColor,
        animationSpec = motionScheme.defaultEffectsSpec(),
        label = "pageTopEdgeColor",
    )
    val animatedBottomColor by animateColorAsState(
        targetValue = targetBottomColor,
        animationSpec = motionScheme.defaultEffectsSpec(),
        label = "pageBottomEdgeColor",
    )

    val view = LocalView.current
    val isSystemDark = isSystemInDarkTheme()
    val lightStatusBars = targetTopColor.luminance() > 0.5f
    val lightNavigationBars = targetBottomColor.luminance() > 0.5f

    SideEffect {
        val window = view.context.findActivity()?.window ?: return@SideEffect
        val controller = WindowCompat.getInsetsController(window, view)
        controller.isAppearanceLightStatusBars = lightStatusBars
        controller.isAppearanceLightNavigationBars = lightNavigationBars
    }

    DisposableEffect(view, isSystemDark) {
        onDispose {
            val window = view.context.findActivity()?.window ?: return@onDispose
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !isSystemDark
            controller.isAppearanceLightNavigationBars = !isSystemDark
        }
    }

    BackHandler(enabled = readingMode == ReadingMode.WEBTOON && activeBubble != null) {
        viewModel.dismissActiveBubble()
    }

    fun handleStepForward() {
        if (readingMode == ReadingMode.WEBTOON) {
            if (activeBubble != null) {
                viewModel.stepBubbleInWebtoon(true)
            } else {
                webtoonBeatCommands.tryEmit(WebtoonBeatCommand.SCROLL_DOWN)
            }
        } else {
            viewModel.stepForward()
        }
    }

    fun handleStepBackward() {
        if (readingMode == ReadingMode.WEBTOON) {
            if (activeBubble != null) {
                viewModel.stepBubbleInWebtoon(false)
            } else {
                webtoonBeatCommands.tryEmit(WebtoonBeatCommand.SCROLL_UP)
            }
        } else {
            viewModel.stepBackward()
        }
    }

    val volumeKeyController = LocalVolumeKeyController.current
    DisposableEffect(volumeKeyController, viewModel, readingMode, activeBubble) {
        val listener = object : VolumeKeyListener {
            override fun onVolumeUp(): Boolean {
                handleStepBackward()
                return true
            }

            override fun onVolumeDown(): Boolean {
                handleStepForward()
                return true
            }
        }
        volumeKeyController?.registerListener(listener)
        onDispose {
            volumeKeyController?.unregisterListener(listener)
        }
    }

    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown) {
                    when (event.key) {
                        Key.VolumeDown -> {
                            handleStepForward()
                            true
                        }

                        Key.VolumeUp -> {
                            handleStepBackward()
                            true
                        }

                        else -> false
                    }
                } else {
                    false
                }
            },
    ) {
        if (readingMode == ReadingMode.WEBTOON) {
            val totalPages = viewModel.totalPageCount().coerceAtLeast(comic?.pageCount ?: 0)
            WebtoonReaderView(
                totalPages = totalPages,
                pageDimensionsByPage = pageDimensionsByPage,
                bubblesByPage = bubblesByPage,
                currentPage = currentPage,
                activeBubble = activeBubble,
                bubbleZoomEnabled = bubbleZoomEnabled,
                preferredMagnification = preferredMagnification,
                sidePaddingFraction = webtoonSidePadding,
                pageGapEnabled = webtoonPageGapEnabled,
                backgroundColor = animatedTopColor,
                jumpRequest = webtoonJumpRequest,
                beatCommands = webtoonBeatCommands,
                onVisiblePageChanged = { pageIdx, slicesByPage ->
                    viewModel.onWebtoonVisiblePageChanged(pageIdx, slicesByPage)
                },
                onZoomScaleChanged = { scale ->
                    webtoonZoomScale = scale
                },
                onTapBubble = { pageIdx, bubbleIdx ->
                    viewModel.focusBubbleInWebtoon(pageIdx, bubbleIdx)
                },
                onStepBubble = { forward ->
                    viewModel.stepBubbleInWebtoon(forward)
                },
                onDismissBubble = { viewModel.dismissActiveBubble() },
                onToggleHud = { viewModel.toggleHud() },
                onHideHud = { viewModel.hideHud() },
                onNavigateBack = {
                    viewModel.markCompleted()
                    onNavigateBack()
                },
                getCachedSlice = { slice -> viewModel.getCachedSlice(slice) },
                loadSlice = { slice -> viewModel.getOrLoadSlice(slice) },
                getCachedPage = { pageIdx -> viewModel.getCachedPage(pageIdx) },
                loadPage = { pageIdx -> viewModel.getOrLoadPage(pageIdx) },
                getCachedCutout = { bubbleId -> viewModel.getCachedBubbleCutout(bubbleId) },
                extractCutout = { bmp, bubble -> viewModel.getOrExtractBubbleCutout(bmp, bubble) },
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            BoxWithConstraints(
                modifier = Modifier.fillMaxSize(),
            ) {
                val viewportW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
                val viewportH = constraints.maxHeight.toFloat().coerceAtLeast(1f)
                val pageBmp = currentPageBitmap
                val hasValidPage = pageBmp != null &&
                    !pageBmp.isRecycled &&
                    pageBmp.width > 0 &&
                    pageBmp.height > 0

                val fitScale = if (hasValidPage) {
                    min(viewportW / pageBmp!!.width.toFloat(), viewportH / pageBmp.height.toFloat())
                } else {
                    1f
                }
                val drawnW = if (hasValidPage) pageBmp!!.width * fitScale else viewportW
                val drawnH = if (hasValidPage) pageBmp!!.height * fitScale else viewportH
                val pageLeft = (viewportW - drawnW) / 2f
                val pageTop = (viewportH - drawnH) / 2f

                val latestHasValidPage by rememberUpdatedState(hasValidPage)
                val latestPageLeft by rememberUpdatedState(pageLeft)
                val latestPageTop by rememberUpdatedState(pageTop)
                val latestDrawnW by rememberUpdatedState(drawnW)
                val latestDrawnH by rememberUpdatedState(drawnH)
                val latestViewportW by rememberUpdatedState(viewportW)
                val latestViewportH by rememberUpdatedState(viewportH)
                val latestPageBubbles by rememberUpdatedState(pageBubbles)
                val latestActiveBubble by rememberUpdatedState(activeBubble)
                val latestActiveBubbleIndex by rememberUpdatedState(activeBubbleIndex)
                val latestBubbleZoomEnabled by rememberUpdatedState(bubbleZoomEnabled)
                val latestPreferredMagnification by rememberUpdatedState(preferredMagnification)

                val topStop = if (!hasValidPage || pageTop <= 1f) {
                    0f
                } else {
                    (pageTop / viewportH + 0.01f).coerceIn(0.01f, 0.49f)
                }
                val bottomStop = if (!hasValidPage || pageTop + drawnH >= viewportH - 1f) {
                    1f
                } else {
                    ((pageTop + drawnH) / viewportH - 0.01f).coerceIn(0.51f, 0.99f)
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                colorStops = arrayOf(
                                    0f to animatedTopColor,
                                    topStop to animatedTopColor,
                                    bottomStop to animatedBottomColor,
                                    1f to animatedBottomColor,
                                ),
                            ),
                        )
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onTap = { offset ->
                                    val currentActive = latestActiveBubble
                                    if (currentActive != null && latestHasValidPage) {
                                        val overlayBounds = computeBubbleZoomOverlayBounds(
                                            origLeft = latestPageLeft + currentActive.normLeft * latestDrawnW,
                                            origTop = latestPageTop + currentActive.normTop * latestDrawnH,
                                            origWidth = (currentActive.normRight - currentActive.normLeft) * latestDrawnW,
                                            origHeight = (currentActive.normBottom - currentActive.normTop) * latestDrawnH,
                                            viewportWidth = latestViewportW,
                                            viewportHeight = latestViewportH,
                                            preferredMagnification = latestPreferredMagnification,
                                        )
                                        val tappedInsideOverlay =
                                            offset.x in overlayBounds.left..(overlayBounds.left + overlayBounds.width) &&
                                                offset.y in overlayBounds.top..(overlayBounds.top + overlayBounds.height)
                                        if (tappedInsideOverlay) {
                                            viewModel.dismissActiveBubble()
                                            return@detectTapGestures
                                        }
                                    }

                                    if (
                                        latestBubbleZoomEnabled &&
                                        latestHasValidPage &&
                                        latestPageBubbles.isNotEmpty() &&
                                        offset.x in latestPageLeft..(latestPageLeft + latestDrawnW) &&
                                        offset.y in latestPageTop..(latestPageTop + latestDrawnH)
                                    ) {
                                        val normX = ((offset.x - latestPageLeft) / latestDrawnW).coerceIn(0f, 1f)
                                        val normY = ((offset.y - latestPageTop) / latestDrawnH).coerceIn(0f, 1f)
                                        val tappedIdx = WebtoonStripPlanner.findTappedBubble(
                                            bubbles = latestPageBubbles,
                                            tapNormX = normX,
                                            tapNormY = normY,
                                        )
                                        if (tappedIdx != null) {
                                            if (tappedIdx == latestActiveBubbleIndex) {
                                                viewModel.dismissActiveBubble()
                                            } else {
                                                viewModel.focusBubble(tappedIdx)
                                            }
                                            return@detectTapGestures
                                        }
                                    }

                                    val width = size.width.toFloat().coerceAtLeast(1f)
                                    val fractionX = offset.x / width
                                    when {
                                        fractionX < 0.35f -> viewModel.stepBackward()
                                        fractionX > 0.65f -> viewModel.stepForward()
                                        else -> {
                                            if (currentActive != null) {
                                                viewModel.dismissActiveBubble()
                                            } else {
                                                viewModel.toggleHud()
                                            }
                                        }
                                    }
                                },
                            )
                        },
                )

                if (hasValidPage) {
                    val bmp = pageBmp!!
                    val pageImage = remember(bmp) { bmp.asImageBitmap() }
                    Image(
                        bitmap = pageImage,
                        contentDescription = "Page ${currentPage + 1}",
                        contentScale = ContentScale.Fit,
                        filterQuality = FilterQuality.Medium,
                        modifier = Modifier.fillMaxSize(),
                    )
                    if (activeBubble != null) {
                        BubbleZoomOverlay(
                            pageBitmap = bmp,
                            activeBubble = activeBubble,
                            origLeft = pageLeft + activeBubble.normLeft * drawnW,
                            origTop = pageTop + activeBubble.normTop * drawnH,
                            origWidth = (activeBubble.normRight - activeBubble.normLeft) * drawnW,
                            origHeight = (activeBubble.normBottom - activeBubble.normTop) * drawnH,
                            viewportWidth = viewportW,
                            viewportHeight = viewportH,
                            preferredMagnification = preferredMagnification,
                            getCachedCutout = { bubbleId -> viewModel.getCachedBubbleCutout(bubbleId) },
                            extractCutout = { bitmap, bubble -> viewModel.getOrExtractBubbleCutout(bitmap, bubble) },
                        )
                    }
                }

                if (isPageLoading && pageBmp == null) {
                    ContainedLoadingIndicator(
                        modifier = Modifier.align(Alignment.Center),
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = hudVisible,
            enter = fadeIn(motionScheme.fastEffectsSpec()) +
                slideInVertically(motionScheme.defaultSpatialSpec()) { -it },
            exit = fadeOut(motionScheme.fastEffectsSpec()) +
                slideOutVertically(motionScheme.defaultSpatialSpec()) { -it },
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(horizontal = Spacing.l, vertical = Spacing.m),
        ) {
            val activeComic = comic
            val totalPages = activeComic?.pageCount ?: 1
            Surface(
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurface,
                shadowElevation = 6.dp,
                modifier = Modifier
                    .widthIn(max = 600.dp)
                    .fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = Spacing.s, vertical = Spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.s),
                ) {
                    IconButton(
                        onClick = onNavigateBack,
                        shapes = IconButtonDefaults.shapes(),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back to library",
                        )
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = activeComic?.title ?: "Loading",
                            style = MaterialTheme.typography.titleMediumEmphasized,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val modeTag = if (readingMode == ReadingMode.WEBTOON) " • Webtoon" else ""
                        val bubbleText = if (bubbleZoomEnabled && pageBubbles.isNotEmpty()) {
                            if (activeBubbleIndex >= 0) {
                                " • Bubble ${activeBubbleIndex + 1}/${pageBubbles.size}"
                            } else if (readingMode == ReadingMode.PAGED) {
                                " • ${pageBubbles.size} bubbles"
                            } else {
                                ""
                            }
                        } else {
                            ""
                        }
                        Text(
                            text = "Page ${currentPage + 1}/$totalPages$modeTag$bubbleText",
                            style = monoSmallStyle(),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    if (readingMode == ReadingMode.WEBTOON && webtoonZoomScale > 1.05f) {
                        FilledTonalButton(
                            onClick = { webtoonBeatCommands.tryEmit(WebtoonBeatCommand.RESET_ZOOM) },
                            shapes = ButtonDefaults.shapes(),
                            contentPadding = PaddingValues(horizontal = Spacing.m, vertical = Spacing.xs),
                            modifier = Modifier.padding(end = Spacing.xs),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.FitScreen,
                                contentDescription = "Reset strip zoom",
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(Spacing.xs))
                            Text(
                                text = String.format(Locale.US, "%.1fx", webtoonZoomScale),
                                style = MaterialTheme.typography.labelMediumEmphasized,
                            )
                        }
                    } else if (activeComic != null) {
                        FilledTonalButton(
                            onClick = { viewModel.toggleReadingDirection() },
                            shapes = ButtonDefaults.shapes(),
                            contentPadding = PaddingValues(horizontal = Spacing.m, vertical = Spacing.xs),
                            modifier = Modifier.padding(end = Spacing.xs),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.SwapHoriz,
                                contentDescription = "Toggle reading direction",
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(Spacing.xs))
                            Text(
                                text = activeComic.readingDirection.name,
                                style = MaterialTheme.typography.labelMediumEmphasized,
                            )
                        }
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = hudVisible,
            enter = fadeIn(motionScheme.fastEffectsSpec()) +
                slideInVertically(motionScheme.defaultSpatialSpec()) { it },
            exit = fadeOut(motionScheme.fastEffectsSpec()) +
                slideOutVertically(motionScheme.defaultSpatialSpec()) { it },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = Spacing.l, vertical = Spacing.m),
        ) {
            val totalPages = (comic?.pageCount ?: 1).coerceAtLeast(1)
            var sliderPage by remember(currentPage) { mutableFloatStateOf(currentPage.toFloat()) }

            Column(
                modifier = Modifier
                    .widthIn(max = 600.dp)
                    .fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Spacing.m),
            ) {
                Surface(
                    shape = MaterialTheme.shapes.extraLarge,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    shadowElevation = 6.dp,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = Spacing.l, vertical = Spacing.m),
                        verticalArrangement = Arrangement.spacedBy(Spacing.m),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                        ) {
                            ToggleButton(
                                checked = readingMode == ReadingMode.PAGED,
                                onCheckedChange = { checked ->
                                    if (checked) viewModel.setReadingMode(ReadingMode.PAGED)
                                },
                                shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                                modifier = Modifier
                                    .weight(1f)
                                    .semantics { role = Role.RadioButton },
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.MenuBook,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(Spacing.s))
                                Text("Paged")
                            }

                            ToggleButton(
                                checked = readingMode == ReadingMode.WEBTOON,
                                onCheckedChange = { checked ->
                                    if (checked) viewModel.setReadingMode(ReadingMode.WEBTOON)
                                },
                                shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                                modifier = Modifier
                                    .weight(1f)
                                    .semantics { role = Role.RadioButton },
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ViewDay,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(Spacing.s))
                                Text("Webtoon")
                            }
                        }

                        if (totalPages > 1) {
                            Column {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = "Page",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = "${sliderPage.roundToInt() + 1} / $totalPages",
                                        style = monoLabelStyle(),
                                    )
                                }
                                Slider(
                                    value = sliderPage,
                                    onValueChange = { sliderPage = it },
                                    valueRange = 0f..(totalPages - 1).toFloat(),
                                    onValueChangeFinished = {
                                        viewModel.jumpToPage(sliderPage.roundToInt())
                                    },
                                )
                            }
                        }

                        if (readingMode == ReadingMode.WEBTOON) {
                            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "Side padding",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = if (webtoonPageGapEnabled) "Spaced pages" else "Seamless strip",
                                        style = monoSmallStyle(),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(Spacing.s),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Row(
                                        modifier = Modifier.weight(1f),
                                        horizontalArrangement = Arrangement.spacedBy(
                                            ButtonGroupDefaults.ConnectedSpaceBetween,
                                        ),
                                    ) {
                                        WEBTOON_PADDING_OPTIONS.forEachIndexed { idx, (fraction, label) ->
                                            val selected = abs(webtoonSidePadding - fraction) < 0.01f
                                            val shapes = when (idx) {
                                                0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                                                WEBTOON_PADDING_OPTIONS.lastIndex ->
                                                    ButtonGroupDefaults.connectedTrailingButtonShapes()
                                                else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                                            }
                                            ToggleButton(
                                                checked = selected,
                                                onCheckedChange = { checked ->
                                                    if (checked) viewModel.setWebtoonSidePadding(fraction)
                                                },
                                                shapes = shapes,
                                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp),
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .semantics { role = Role.RadioButton },
                                            ) {
                                                Text(
                                                    text = label,
                                                    style = MaterialTheme.typography.labelMedium,
                                                    maxLines = 1,
                                                )
                                            }
                                        }
                                    }

                                    ToggleButton(
                                        checked = webtoonPageGapEnabled,
                                        onCheckedChange = { viewModel.toggleWebtoonPageGap() },
                                        contentPadding = PaddingValues(horizontal = Spacing.m, vertical = 6.dp),
                                    ) {
                                        Text(
                                            text = "Gaps",
                                            style = MaterialTheme.typography.labelMedium,
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                        }

                        Column {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = if (readingMode == ReadingMode.WEBTOON) {
                                        "Tap-bubble zoom"
                                    } else {
                                        "Bubble magnification"
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = String.format(Locale.US, "%.2fx", preferredMagnification),
                                    style = monoLabelStyle(),
                                )
                            }
                            Slider(
                                value = preferredMagnification,
                                onValueChange = { viewModel.setMagnification(it) },
                                enabled = bubbleZoomEnabled,
                                valueRange = ReaderViewModel.MIN_MAGNIFICATION..ReaderViewModel.MAX_MAGNIFICATION,
                            )
                        }
                    }
                }

                HorizontalFloatingToolbar(
                    expanded = true,
                    colors = FloatingToolbarDefaults.vibrantFloatingToolbarColors(),
                ) {
                    IconButton(
                        onClick = { handleStepBackward() },
                        shapes = IconButtonDefaults.shapes(),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.NavigateBefore,
                            contentDescription = if (readingMode == ReadingMode.WEBTOON) {
                                "Scroll up"
                            } else {
                                "Previous bubble or page"
                            },
                        )
                    }
                    Spacer(modifier = Modifier.width(Spacing.xs))
                    FilledTonalIconToggleButton(
                        checked = bubbleZoomEnabled,
                        onCheckedChange = { viewModel.toggleBubbleZoom() },
                        shapes = IconButtonDefaults.toggleableShapes(),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ZoomIn,
                            contentDescription = if (bubbleZoomEnabled) {
                                "Disable Bubble Zoom"
                            } else {
                                "Enable Bubble Zoom"
                            },
                        )
                    }
                    Spacer(modifier = Modifier.width(Spacing.xs))
                    FilledTonalIconToggleButton(
                        checked = readingMode == ReadingMode.WEBTOON,
                        onCheckedChange = { checked ->
                            viewModel.setReadingMode(if (checked) ReadingMode.WEBTOON else ReadingMode.PAGED)
                        },
                        shapes = IconButtonDefaults.toggleableShapes(),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ViewDay,
                            contentDescription = if (readingMode == ReadingMode.WEBTOON) {
                                "Switch to Paged mode"
                            } else {
                                "Switch to Webtoon mode"
                            },
                        )
                    }
                    Spacer(modifier = Modifier.width(Spacing.xs))
                    IconButton(
                        onClick = { handleStepForward() },
                        shapes = IconButtonDefaults.shapes(),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.NavigateNext,
                            contentDescription = if (readingMode == ReadingMode.WEBTOON) {
                                "Scroll down"
                            } else {
                                "Next bubble or page"
                            },
                        )
                    }
                }
            }
        }
    }
}
