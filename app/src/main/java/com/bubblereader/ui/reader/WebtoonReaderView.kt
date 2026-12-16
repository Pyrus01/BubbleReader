package com.bubblereader.ui.reader

import android.graphics.Bitmap
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.bubblereader.comic.PageDimensions
import com.bubblereader.data.db.BubbleEntity
import com.bubblereader.ui.theme.Spacing
import com.bubblereader.ui.theme.monoSmallStyle
import kotlin.math.abs
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

private const val MAX_WEBTOON_ZOOM: Float = 3.0f
private const val DOUBLE_TAP_WEBTOON_ZOOM: Float = 2.2f

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun WebtoonReaderView(
    totalPages: Int,
    pageDimensionsByPage: Map<Int, PageDimensions>,
    bubblesByPage: Map<Int, List<BubbleEntity>>,
    currentPage: Int,
    activeBubble: BubbleEntity?,
    bubbleZoomEnabled: Boolean,
    preferredMagnification: Float,
    sidePaddingFraction: Float,
    pageGapEnabled: Boolean,
    backgroundColor: Color,
    jumpRequest: WebtoonJumpRequest,
    beatCommands: SharedFlow<WebtoonBeatCommand>,
    onVisiblePageChanged: (pageIndex: Int, slicesByPage: Map<Int, List<WebtoonSlice>>) -> Unit,
    onZoomScaleChanged: (Float) -> Unit,
    onTapBubble: (pageIndex: Int, bubbleIndex: Int) -> Unit,
    onStepBubble: (forward: Boolean) -> Unit,
    onDismissBubble: () -> Unit,
    onToggleHud: () -> Unit,
    onHideHud: () -> Unit,
    onNavigateBack: () -> Unit,
    getCachedSlice: (WebtoonSlice) -> Bitmap?,
    loadSlice: suspend (WebtoonSlice) -> Bitmap?,
    getCachedPage: (Int) -> Bitmap?,
    loadPage: suspend (Int) -> Bitmap?,
    getCachedCutout: (Long) -> BubbleCutout?,
    extractCutout: suspend (Bitmap, BubbleEntity) -> BubbleCutout?,
    modifier: Modifier = Modifier,
) {
    val coroutineScope = rememberCoroutineScope()
    val density = LocalDensity.current
    val motionScheme = MaterialTheme.motionScheme

    val stripPlan = remember(totalPages, pageDimensionsByPage) {
        val allSlices = ArrayList<WebtoonSlice>(totalPages.coerceAtLeast(1))
        val byPage = HashMap<Int, List<WebtoonSlice>>(totalPages.coerceAtLeast(1))
        val firstKnownDims = pageDimensionsByPage.values.firstOrNull()
        val pageStartIndices = HashMap<Int, Int>(totalPages.coerceAtLeast(1))
        for (pageIdx in 0 until totalPages) {
            pageStartIndices[pageIdx] = allSlices.size
            val dims = pageDimensionsByPage[pageIdx] ?: firstKnownDims
            val pageSlices = WebtoonStripPlanner.planPageSlices(pageIdx, dims)
            byPage[pageIdx] = pageSlices
            allSlices.addAll(pageSlices)
        }
        Triple(allSlices, byPage, pageStartIndices)
    }

    val slices = stripPlan.first
    val slicesByPage = stripPlan.second
    val pageStartIndices = stripPlan.third

    val initialListIndex = remember(jumpRequest.pageIndex) {
        pageStartIndices[jumpRequest.pageIndex] ?: 0
    }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = initialListIndex)

    var zoomScale by remember { mutableFloatStateOf(1f) }
    var panX by remember { mutableFloatStateOf(0f) }
    var zoomAnimJob by remember { mutableStateOf<Job?>(null) }

    var lastHandledJumpNonce by remember { mutableStateOf(-1) }
    var lastAnchoredListIndex by remember { mutableStateOf<Int?>(null) }
    var userHasScrolled by remember { mutableStateOf(false) }
    var isProgrammaticScroll by remember { mutableStateOf(false) }

    LaunchedEffect(zoomScale) {
        onZoomScaleChanged(zoomScale)
    }

    LaunchedEffect(jumpRequest.nonce, pageStartIndices) {
        if (jumpRequest.nonce <= 0 || slices.isEmpty()) return@LaunchedEffect
        val targetIdx = (pageStartIndices[jumpRequest.pageIndex] ?: 0)
            .coerceIn(0, (slices.size - 1).coerceAtLeast(0))
        val isNewJump = jumpRequest.nonce != lastHandledJumpNonce
        val needsDimensionReanchor = !userHasScrolled && lastAnchoredListIndex != targetIdx
        if (isNewJump || needsDimensionReanchor) {
            if (isNewJump) {
                lastHandledJumpNonce = jumpRequest.nonce
                userHasScrolled = false
            }
            lastAnchoredListIndex = targetIdx
            isProgrammaticScroll = true
            try {
                listState.scrollToItem(targetIdx)
            } finally {
                isProgrammaticScroll = false
            }
        }
    }

    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { scrolling ->
                if (scrolling && !isProgrammaticScroll) {
                    userHasScrolled = true
                    onHideHud()
                    onDismissBubble()
                }
            }
    }

    val latestSlicesByPage by rememberUpdatedState(slicesByPage)
    val latestOnVisiblePageChanged by rememberUpdatedState(onVisiblePageChanged)

    LaunchedEffect(listState, slices) {
        if (slices.isEmpty()) return@LaunchedEffect
        snapshotFlow {
            val info = listState.layoutInfo
            val visibleStripItems = info.visibleItemsInfo.mapNotNull { item ->
                val slice = slices.getOrNull(item.index) ?: return@mapNotNull null
                VisibleStripItem(
                    pageIndex = slice.pageIndex,
                    topPx = item.offset,
                    bottomPx = item.offset + item.size,
                )
            }
            WebtoonStripPlanner.computeVisiblePage(
                visibleItems = visibleStripItems,
                viewportTop = info.viewportStartOffset,
                viewportBottom = info.viewportEndOffset,
                fallbackPage = currentPage,
            )
        }
            .distinctUntilChanged()
            .collect { visiblePage ->
                latestOnVisiblePageChanged(visiblePage, latestSlicesByPage)
            }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(backgroundColor),
    ) {
        val viewportW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val viewportH = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        val sidePaddingDp = maxWidth * sidePaddingFraction
        val sidePaddingPx = with(density) { sidePaddingDp.toPx() }
        val stripWidthPx = (viewportW - 2f * sidePaddingPx).coerceAtLeast(1f)
        val pageGapDp = if (pageGapEnabled) 8.dp else 0.dp
        val statusBarTopPadding = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
        val navBarBottomPadding = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

        fun animateZoomTo(targetScale: Float, targetPanX: Float) {
            zoomAnimJob?.cancel()
            zoomAnimJob = coroutineScope.launch {
                val startScale = zoomScale
                val startPanX = panX
                Animatable(0f).animateTo(
                    targetValue = 1f,
                    animationSpec = motionScheme.defaultSpatialSpec(),
                ) {
                    val f = value
                    zoomScale = startScale + (targetScale - startScale) * f
                    panX = WebtoonStripPlanner.clampWebtoonPanX(
                        panX = startPanX + (targetPanX - startPanX) * f,
                        viewportWidth = viewportW,
                        zoomScale = zoomScale,
                    )
                }
                zoomScale = targetScale
                panX = WebtoonStripPlanner.clampWebtoonPanX(targetPanX, viewportW, targetScale)
            }
        }

        LaunchedEffect(beatCommands, viewportH) {
            beatCommands.collect { command ->
                when (command) {
                    WebtoonBeatCommand.SCROLL_DOWN -> {
                        onHideHud()
                        isProgrammaticScroll = true
                        try {
                            listState.animateScrollBy(0.75f * viewportH)
                        } finally {
                            isProgrammaticScroll = false
                        }
                    }

                    WebtoonBeatCommand.SCROLL_UP -> {
                        onHideHud()
                        isProgrammaticScroll = true
                        try {
                            listState.animateScrollBy(-0.75f * viewportH)
                        } finally {
                            isProgrammaticScroll = false
                        }
                    }

                    WebtoonBeatCommand.RESET_ZOOM -> {
                        animateZoomTo(1f, 0f)
                    }
                }
            }
        }

        val latestActiveBubble by rememberUpdatedState(activeBubble)
        val latestBubbleZoomEnabled by rememberUpdatedState(bubbleZoomEnabled)
        val latestBubblesByPage by rememberUpdatedState(bubblesByPage)
        val latestSlices by rememberUpdatedState(slices)
        val latestSidePaddingPx by rememberUpdatedState(sidePaddingPx)
        val latestStripWidthPx by rememberUpdatedState(stripWidthPx)
        val latestPreferredMagnification by rememberUpdatedState(preferredMagnification)

        fun findTappedBubbleAt(tapOffset: Offset): Pair<Int, Int>? {
            if (!latestBubbleZoomEnabled) return null
            val contentX = ((tapOffset.x - viewportW * 0.5f) - panX) / zoomScale + viewportW * 0.5f
            val contentY = (tapOffset.y - viewportH * 0.5f) / zoomScale + viewportH * 0.5f
            val localXInStrip = contentX - latestSidePaddingPx
            if (localXInStrip !in 0f..latestStripWidthPx) return null
            val info = listState.layoutInfo
            val viewportOffsetY = info.viewportStartOffset + contentY
            val hitItem = info.visibleItemsInfo.firstOrNull { item ->
                viewportOffsetY >= item.offset && viewportOffsetY <= item.offset + item.size
            }
            val hitSlice = hitItem?.let { latestSlices.getOrNull(it.index) }
            if (hitItem != null && hitSlice != null && hitItem.size > 0) {
                val normX = (localXInStrip / latestStripWidthPx).coerceIn(0f, 1f)
                val localYFrac = ((viewportOffsetY - hitItem.offset) / hitItem.size.toFloat()).coerceIn(0f, 1f)
                val normY = hitSlice.normTop + (hitSlice.normBottom - hitSlice.normTop) * localYFrac
                val pageBubbles = latestBubblesByPage[hitSlice.pageIndex] ?: emptyList()
                val tappedBubbleIdx = WebtoonStripPlanner.findTappedBubble(pageBubbles, normX, normY)
                if (tappedBubbleIdx != null) {
                    return hitSlice.pageIndex to tappedBubbleIdx
                }
            }
            return null
        }

        fun handleSingleTap(tapOffset: Offset) {
            val currentActive = latestActiveBubble
            if (currentActive != null) {
                val bubbleOrigin = computeWebtoonBubbleOriginRect(
                    bubble = currentActive,
                    slices = latestSlices,
                    listState = listState,
                    sidePaddingPx = latestSidePaddingPx,
                    stripWidthPx = latestStripWidthPx,
                    viewportW = viewportW,
                    viewportH = viewportH,
                    zoomScale = zoomScale,
                    panX = panX,
                )
                val overlayBounds = computeBubbleZoomOverlayBounds(
                    origLeft = bubbleOrigin.left,
                    origTop = bubbleOrigin.top,
                    origWidth = bubbleOrigin.width,
                    origHeight = bubbleOrigin.height,
                    viewportWidth = viewportW,
                    viewportHeight = viewportH,
                    preferredMagnification = latestPreferredMagnification,
                )
                val tappedInsideOverlay =
                    tapOffset.x in overlayBounds.left..(overlayBounds.left + overlayBounds.width) &&
                        tapOffset.y in overlayBounds.top..(overlayBounds.top + overlayBounds.height)
                if (tappedInsideOverlay) {
                    onDismissBubble()
                    return
                }
                val tappedBubble = findTappedBubbleAt(tapOffset)
                if (tappedBubble != null) {
                    val (hitPage, hitIdx) = tappedBubble
                    val hitEntity = latestBubblesByPage[hitPage]?.getOrNull(hitIdx)
                    if (hitEntity?.id == currentActive.id) {
                        onDismissBubble()
                    } else {
                        onTapBubble(hitPage, hitIdx)
                    }
                    return
                }
                val xFrac = tapOffset.x / viewportW
                when {
                    xFrac < 0.35f -> onStepBubble(false)
                    xFrac > 0.65f -> onStepBubble(true)
                    else -> onDismissBubble()
                }
                return
            }

            val tappedBubble = findTappedBubbleAt(tapOffset)
            if (tappedBubble != null) {
                onTapBubble(tappedBubble.first, tappedBubble.second)
                return
            }

            when (WebtoonStripPlanner.computeWebtoonTapAction(tapOffset.y / viewportH)) {
                WebtoonTapAction.SCROLL_UP -> {
                    onHideHud()
                    coroutineScope.launch {
                        isProgrammaticScroll = true
                        try {
                            listState.animateScrollBy(-0.75f * viewportH)
                        } finally {
                            isProgrammaticScroll = false
                        }
                    }
                }

                WebtoonTapAction.SCROLL_DOWN -> {
                    onHideHud()
                    coroutineScope.launch {
                        isProgrammaticScroll = true
                        try {
                            listState.animateScrollBy(0.75f * viewportH)
                        } finally {
                            isProgrammaticScroll = false
                        }
                    }
                }

                WebtoonTapAction.TOGGLE_HUD -> {
                    onToggleHud()
                }
            }
        }

        var pendingSingleTapJob by remember { mutableStateOf<Job?>(null) }
        var lastTapTimeMs by remember { mutableLongStateOf(0L) }
        var lastTapOffset by remember { mutableStateOf(Offset.Zero) }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(viewportW, viewportH) {
                    val touchSlop = viewConfiguration.touchSlop
                    val doubleTapTimeout = viewConfiguration.doubleTapTimeoutMillis
                    val doubleTapSlop = touchSlop * 3f
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        val wasScrollingAtDown = listState.isScrollInProgress
                        val downPos = down.position
                        var movedPastSlop = false
                        var hadMultiTouch = false
                        var pinchPastSlop = false
                        var zoomChangeAccum = 1f
                        var childConsumedTap = false

                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.isEmpty()) {
                                val finalEvent = awaitPointerEvent(PointerEventPass.Final)
                                if (finalEvent.changes.any { it.isConsumed }) {
                                    childConsumedTap = true
                                }
                                break
                            }

                            if (pressed.size >= 2) {
                                hadMultiTouch = true
                                pendingSingleTapJob?.cancel()
                                zoomAnimJob?.cancel()
                                onHideHud()
                                onDismissBubble()

                                val zoomChange = event.calculateZoom()
                                val panChange = event.calculatePan()
                                if (!pinchPastSlop) {
                                    zoomChangeAccum *= zoomChange
                                    val centroidSize = event.calculateCentroidSize(useCurrent = false)
                                    val zoomMotion = abs(1f - zoomChangeAccum) * centroidSize
                                    if (zoomMotion > touchSlop || panChange.getDistance() > touchSlop) {
                                        pinchPastSlop = true
                                    }
                                }
                                if (pinchPastSlop) {
                                    val newScale = (zoomScale * zoomChange).coerceIn(1f, MAX_WEBTOON_ZOOM)
                                    zoomScale = newScale
                                    panX = WebtoonStripPlanner.clampWebtoonPanX(
                                        panX = panX + panChange.x,
                                        viewportWidth = viewportW,
                                        zoomScale = newScale,
                                    )
                                    if (abs(panChange.y) > 0.25f) {
                                        listState.dispatchRawDelta(-panChange.y / newScale)
                                    }
                                    event.changes.forEach { change ->
                                        if (change.positionChanged()) {
                                            change.consume()
                                        }
                                    }
                                }
                            } else {
                                val change = pressed.first()
                                if ((change.position - downPos).getDistance() > touchSlop) {
                                    movedPastSlop = true
                                }
                                if (zoomScale > 1.01f && movedPastSlop && !hadMultiTouch) {
                                    val delta = change.position - change.previousPosition
                                    if (delta != Offset.Zero) {
                                        onHideHud()
                                        onDismissBubble()
                                        panX = WebtoonStripPlanner.clampWebtoonPanX(
                                            panX = panX + delta.x,
                                            viewportWidth = viewportW,
                                            zoomScale = zoomScale,
                                        )
                                        if (abs(delta.y) > 0.25f) {
                                            listState.dispatchRawDelta(-delta.y / zoomScale)
                                        }
                                        change.consume()
                                    }
                                }
                            }
                        }

                        if (!wasScrollingAtDown && !movedPastSlop && !hadMultiTouch && !childConsumedTap) {
                            val now = System.currentTimeMillis()
                            val isDoubleTap = latestActiveBubble == null &&
                                (now - lastTapTimeMs) <= doubleTapTimeout &&
                                (downPos - lastTapOffset).getDistance() <= doubleTapSlop

                            if (isDoubleTap) {
                                pendingSingleTapJob?.cancel()
                                lastTapTimeMs = 0L
                                if (zoomScale > 1.05f) {
                                    animateZoomTo(1f, 0f)
                                } else {
                                    val targetZoom = DOUBLE_TAP_WEBTOON_ZOOM
                                    val targetPanX = WebtoonStripPlanner.computeDoubleTapPanX(
                                        tapX = downPos.x,
                                        viewportWidth = viewportW,
                                        targetZoom = targetZoom,
                                    )
                                    animateZoomTo(targetZoom, targetPanX)
                                }
                            } else {
                                lastTapTimeMs = now
                                lastTapOffset = downPos
                                if (latestActiveBubble != null) {
                                    handleSingleTap(downPos)
                                } else {
                                    pendingSingleTapJob?.cancel()
                                    pendingSingleTapJob = coroutineScope.launch {
                                        delay(doubleTapTimeout)
                                        handleSingleTap(downPos)
                                    }
                                }
                            }
                        }
                    }
                },
        ) {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(top = statusBarTopPadding, bottom = navBarBottomPadding),
                userScrollEnabled = zoomScale <= 1.01f,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        transformOrigin = TransformOrigin.Center
                        scaleX = zoomScale
                        scaleY = zoomScale
                        translationX = panX
                    },
            ) {
                itemsIndexed(
                    items = slices,
                    key = { _, slice -> slice.key },
                ) { index, slice ->
                    val nextSlice = slices.getOrNull(index + 1)
                    val addGapAfter = pageGapEnabled &&
                        nextSlice != null &&
                        nextSlice.pageIndex != slice.pageIndex
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = sidePaddingDp),
                    ) {
                        WebtoonSliceItem(
                            slice = slice,
                            getCachedSlice = getCachedSlice,
                            loadSlice = loadSlice,
                        )
                        if (addGapAfter) {
                            Spacer(modifier = Modifier.height(pageGapDp))
                        }
                    }
                }

                if (totalPages > 0) {
                    item(key = "webtoon_end_footer") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = Spacing.xl, vertical = Spacing.xxl),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(Spacing.m),
                        ) {
                            Text(
                                text = "End of issue • $totalPages pages",
                                style = monoSmallStyle(),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            FilledTonalButton(
                                onClick = onNavigateBack,
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.size(Spacing.s))
                                Text("Back to library")
                            }
                        }
                    }
                }
            }

            if (activeBubble != null) {
                var activePageBitmap by remember(activeBubble.pageIndex) {
                    mutableStateOf(getCachedPage(activeBubble.pageIndex))
                }
                LaunchedEffect(activeBubble.pageIndex) {
                    val bmp = activePageBitmap
                    if (bmp == null || bmp.isRecycled) {
                        activePageBitmap = loadPage(activeBubble.pageIndex)
                    }
                }
                val validPageBmp = activePageBitmap
                if (validPageBmp != null && !validPageBmp.isRecycled) {
                    val bubbleOrigin by remember(
                        activeBubble.id,
                        listState,
                        zoomScale,
                        panX,
                        sidePaddingPx,
                        stripWidthPx,
                    ) {
                        derivedStateOf {
                            computeWebtoonBubbleOriginRect(
                                bubble = activeBubble,
                                slices = slices,
                                listState = listState,
                                sidePaddingPx = sidePaddingPx,
                                stripWidthPx = stripWidthPx,
                                viewportW = viewportW,
                                viewportH = viewportH,
                                zoomScale = zoomScale,
                                panX = panX,
                            )
                        }
                    }
                    BubbleZoomOverlay(
                        pageBitmap = validPageBmp,
                        activeBubble = activeBubble,
                        origLeft = bubbleOrigin.left,
                        origTop = bubbleOrigin.top,
                        origWidth = bubbleOrigin.width,
                        origHeight = bubbleOrigin.height,
                        viewportWidth = viewportW,
                        viewportHeight = viewportH,
                        preferredMagnification = preferredMagnification,
                        getCachedCutout = getCachedCutout,
                        extractCutout = extractCutout,
                    )
                }
            }
        }
    }
}

private fun computeWebtoonBubbleOriginRect(
    bubble: BubbleEntity,
    slices: List<WebtoonSlice>,
    listState: LazyListState,
    sidePaddingPx: Float,
    stripWidthPx: Float,
    viewportW: Float,
    viewportH: Float,
    zoomScale: Float,
    panX: Float,
): ScreenRect {
    val info = listState.layoutInfo
    val pageItems = info.visibleItemsInfo.mapNotNull { item ->
        val slice = slices.getOrNull(item.index) ?: return@mapNotNull null
        if (slice.pageIndex == bubble.pageIndex) item to slice else null
    }
    if (pageItems.isEmpty()) {
        val estW = ((bubble.normRight - bubble.normLeft) * stripWidthPx).coerceIn(48f, viewportW * 0.6f)
        val estH = (estW * 0.75f).coerceIn(48f, viewportH * 0.4f)
        return ScreenRect(
            left = (viewportW - estW) * 0.5f,
            top = (viewportH - estH) * 0.45f,
            width = estW,
            height = estH,
        )
    }
    val (firstItem, firstSlice) = pageItems.first()
    val sliceNormSpan = (firstSlice.normBottom - firstSlice.normTop).coerceAtLeast(0.001f)
    val estimatedPageHeightPx = firstItem.size.toFloat() / sliceNormSpan
    val estimatedPageTopInViewport =
        (firstItem.offset - info.viewportStartOffset) - firstSlice.normTop * estimatedPageHeightPx

    val unzoomedLeft = sidePaddingPx + bubble.normLeft * stripWidthPx
    val unzoomedTop = estimatedPageTopInViewport + bubble.normTop * estimatedPageHeightPx
    val unzoomedW = ((bubble.normRight - bubble.normLeft) * stripWidthPx).coerceAtLeast(24f)
    val unzoomedH = ((bubble.normBottom - bubble.normTop) * estimatedPageHeightPx).coerceAtLeast(24f)

    val screenLeft = (unzoomedLeft - viewportW * 0.5f) * zoomScale + viewportW * 0.5f + panX
    val screenTop = (unzoomedTop - viewportH * 0.5f) * zoomScale + viewportH * 0.5f
    return ScreenRect(
        left = screenLeft,
        top = screenTop,
        width = unzoomedW * zoomScale,
        height = unzoomedH * zoomScale,
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun WebtoonSliceItem(
    slice: WebtoonSlice,
    getCachedSlice: (WebtoonSlice) -> Bitmap?,
    loadSlice: suspend (WebtoonSlice) -> Bitmap?,
) {
    var bitmap by remember(slice.key) {
        mutableStateOf(getCachedSlice(slice))
    }

    LaunchedEffect(slice.key) {
        val current = bitmap
        if (current == null || current.isRecycled) {
            bitmap = loadSlice(slice)
        }
    }

    val validBitmap = bitmap?.takeIf { !it.isRecycled }
    val resolvedAspect = remember(slice.aspectRatio, validBitmap) {
        if (validBitmap != null && validBitmap.height > 0) {
            (validBitmap.width.toFloat() / validBitmap.height.toFloat()).coerceIn(0.15f, 4.0f)
        } else {
            slice.aspectRatio
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(resolvedAspect),
        contentAlignment = Alignment.Center,
    ) {
        if (validBitmap != null) {
            val imageBitmap = remember(validBitmap) { validBitmap.asImageBitmap() }
            val description = if (slice.sliceCount > 1) {
                "Page ${slice.pageIndex + 1}, section ${slice.sliceIndex + 1}"
            } else {
                "Page ${slice.pageIndex + 1}"
            }
            Image(
                bitmap = imageBitmap,
                contentDescription = description,
                contentScale = ContentScale.FillBounds,
                filterQuality = FilterQuality.Medium,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.surfaceContainerLowest),
                contentAlignment = Alignment.Center,
            ) {
                LoadingIndicator(modifier = Modifier.size(32.dp))
            }
        }
    }
}
