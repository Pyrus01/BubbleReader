package com.bubblereader.ui.reader

import android.graphics.Bitmap
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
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
import androidx.compose.foundation.layout.safeDrawing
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.bubblereader.comic.PageDimensions
import com.bubblereader.data.db.BubbleEntity
import com.bubblereader.data.model.ReadingDirection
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
    readingDirection: ReadingDirection = ReadingDirection.LTR,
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
    var panY by remember { mutableFloatStateOf(0f) }
    var zoomAnimJob by remember { mutableStateOf<Job?>(null) }

    var lastHandledJumpNonce by rememberSaveable { mutableIntStateOf(-1) }
    var lastAnchoredListIndex by rememberSaveable { mutableIntStateOf(-1) }
    var userHasScrolled by rememberSaveable { mutableStateOf(false) }
    var programmaticScrollCount by remember { mutableIntStateOf(0) }
    var pendingSingleTapJob by remember { mutableStateOf<Job?>(null) }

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
            programmaticScrollCount++
            try {
                listState.scrollToItem(targetIdx)
            } finally {
                programmaticScrollCount = (programmaticScrollCount - 1).coerceAtLeast(0)
            }
        }
    }

    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { scrolling ->
                if (scrolling) {
                    pendingSingleTapJob?.cancel()
                    if (programmaticScrollCount == 0) {
                        userHasScrolled = true
                        onHideHud()
                        onDismissBubble()
                    }
                }
            }
    }

    val latestSlicesByPage by rememberUpdatedState(slicesByPage)
    val latestOnVisiblePageChanged by rememberUpdatedState(onVisiblePageChanged)
    val latestCurrentPage by rememberUpdatedState(currentPage)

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
                fallbackPage = latestCurrentPage,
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
        val pageGapPx = with(density) { pageGapDp.toPx() }
        val bubbleHitSlopPx = with(density) { 12.dp.toPx() }
        val statusBarTopPadding = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
        val navBarBottomPadding = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        val safeDrawingPadding = WindowInsets.safeDrawing.asPaddingValues()
        val safeTopPx = maxOf(
            viewportH * 0.04f,
            with(density) { (safeDrawingPadding.calculateTopPadding() + 12.dp).toPx() },
        )
        val safeBottomPx = maxOf(
            viewportH * 0.04f,
            with(density) { (safeDrawingPadding.calculateBottomPadding() + 12.dp).toPx() },
        )

        fun applyZoomedVerticalDelta(deltaY: Float, scale: Float) {
            if (abs(deltaY) <= 0.05f || scale <= 1.001f) return
            var remainingY = deltaY
            if (remainingY > 0f && panY < 0f) {
                val unwind = minOf(remainingY, -panY)
                panY += unwind
                remainingY -= unwind
            } else if (remainingY < 0f && panY > 0f) {
                val unwind = maxOf(remainingY, -panY)
                panY += unwind
                remainingY -= unwind
            }
            if (abs(remainingY) > 0.05f) {
                val requestedScroll = -remainingY / scale
                val consumedScroll = listState.dispatchRawDelta(requestedScroll)
                val unconsumedScreenY = -(requestedScroll - consumedScroll) * scale
                if (abs(unconsumedScreenY) > 0.05f) {
                    panY = WebtoonStripPlanner.clampWebtoonPanY(
                        panY = panY + unconsumedScreenY,
                        viewportHeight = viewportH,
                        zoomScale = scale,
                    )
                }
            }
        }

        fun animateZoomTo(targetScale: Float, targetPanX: Float, targetPanY: Float = 0f) {
            zoomAnimJob?.cancel()
            zoomAnimJob = coroutineScope.launch {
                val startScale = zoomScale
                val startPanX = panX
                val startPanY = panY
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
                    panY = WebtoonStripPlanner.clampWebtoonPanY(
                        panY = startPanY + (targetPanY - startPanY) * f,
                        viewportHeight = viewportH,
                        zoomScale = zoomScale,
                    )
                }
                zoomScale = targetScale
                panX = WebtoonStripPlanner.clampWebtoonPanX(targetPanX, viewportW, targetScale)
                panY = WebtoonStripPlanner.clampWebtoonPanY(targetPanY, viewportH, targetScale)
            }
        }

        LaunchedEffect(beatCommands, viewportH) {
            beatCommands.collect { command ->
                when (command) {
                    WebtoonBeatCommand.SCROLL_DOWN -> {
                        onHideHud()
                        programmaticScrollCount++
                        try {
                            listState.animateScrollBy(0.75f * viewportH)
                        } finally {
                            programmaticScrollCount = (programmaticScrollCount - 1).coerceAtLeast(0)
                        }
                    }

                    WebtoonBeatCommand.SCROLL_UP -> {
                        onHideHud()
                        programmaticScrollCount++
                        try {
                            listState.animateScrollBy(-0.75f * viewportH)
                        } finally {
                            programmaticScrollCount = (programmaticScrollCount - 1).coerceAtLeast(0)
                        }
                    }

                    WebtoonBeatCommand.RESET_ZOOM -> {
                        animateZoomTo(1f, 0f, 0f)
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
        val latestPageGapPx by rememberUpdatedState(pageGapPx)
        val latestPageDimensionsByPage by rememberUpdatedState(pageDimensionsByPage)
        val latestPreferredMagnification by rememberUpdatedState(preferredMagnification)
        val latestReadingDirection by rememberUpdatedState(readingDirection)
        val latestSafeTopPx by rememberUpdatedState(safeTopPx)
        val latestSafeBottomPx by rememberUpdatedState(safeBottomPx)

        fun findTappedBubbleAt(tapOffset: Offset): Pair<Int, Int>? {
            if (!latestBubbleZoomEnabled) return null
            val contentX = ((tapOffset.x - viewportW * 0.5f) - panX) / zoomScale + viewportW * 0.5f
            val contentY = ((tapOffset.y - viewportH * 0.5f) - panY) / zoomScale + viewportH * 0.5f
            val localXInStrip = contentX - latestSidePaddingPx
            if (localXInStrip !in 0f..latestStripWidthPx) return null
            val info = listState.layoutInfo
            val viewportOffsetY = info.viewportStartOffset + contentY
            val hitItem = info.visibleItemsInfo.firstOrNull { item ->
                viewportOffsetY >= item.offset && viewportOffsetY <= item.offset + item.size
            }
            val hitSlice = hitItem?.let { latestSlices.getOrNull(it.index) }
            if (hitItem != null && hitSlice != null && hitItem.size > 0) {
                val gapPx = sliceGapAfterPx(hitItem.index, latestSlices, latestPageGapPx)
                val imageHeightPx = (hitItem.size.toFloat() - gapPx).coerceAtLeast(1f)
                val localYInItem = viewportOffsetY - hitItem.offset
                if (localYInItem > imageHeightPx) return null
                val normX = (localXInStrip / latestStripWidthPx).coerceIn(0f, 1f)
                val localYFrac = (localYInItem / imageHeightPx).coerceIn(0f, 1f)
                val normY = hitSlice.normTop + (hitSlice.normBottom - hitSlice.normTop) * localYFrac
                val sliceNormSpan = (hitSlice.normBottom - hitSlice.normTop).coerceAtLeast(0.001f)
                val estimatedPageHeightPx = (imageHeightPx / sliceNormSpan).coerceAtLeast(1f)
                val pageBubbles = latestBubblesByPage[hitSlice.pageIndex] ?: emptyList()
                val tappedBubbleIdx = WebtoonStripPlanner.findTappedBubble(
                    bubbles = pageBubbles,
                    tapNormX = normX,
                    tapNormY = normY,
                    hitSlopNormX = (bubbleHitSlopPx / latestStripWidthPx).coerceIn(0f, 0.25f),
                    hitSlopNormY = (bubbleHitSlopPx / estimatedPageHeightPx).coerceIn(0f, 0.25f),
                    pageAspectRatio = (latestStripWidthPx / estimatedPageHeightPx).coerceIn(0.05f, 20f),
                )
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
                    panY = panY,
                    pageGapPx = latestPageGapPx,
                    pageDimensions = latestPageDimensionsByPage[currentActive.pageIndex],
                )
                val overlayBounds = computeBubbleZoomOverlayBounds(
                    origLeft = bubbleOrigin.left,
                    origTop = bubbleOrigin.top,
                    origWidth = bubbleOrigin.width,
                    origHeight = bubbleOrigin.height,
                    viewportWidth = viewportW,
                    viewportHeight = viewportH,
                    preferredMagnification = latestPreferredMagnification,
                    safeTopPx = latestSafeTopPx,
                    safeBottomPx = latestSafeBottomPx,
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
                val isRtl = latestReadingDirection == ReadingDirection.RTL
                val xFrac = tapOffset.x / viewportW
                when {
                    xFrac < 0.35f -> onStepBubble(isRtl)
                    xFrac > 0.65f -> onStepBubble(!isRtl)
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
                        programmaticScrollCount++
                        try {
                            listState.animateScrollBy(-0.75f * viewportH)
                        } finally {
                            programmaticScrollCount = (programmaticScrollCount - 1).coerceAtLeast(0)
                        }
                    }
                }

                WebtoonTapAction.SCROLL_DOWN -> {
                    onHideHud()
                    coroutineScope.launch {
                        programmaticScrollCount++
                        try {
                            listState.animateScrollBy(0.75f * viewportH)
                        } finally {
                            programmaticScrollCount = (programmaticScrollCount - 1).coerceAtLeast(0)
                        }
                    }
                }

                WebtoonTapAction.TOGGLE_HUD -> {
                    onToggleHud()
                }
            }
        }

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
                        var wasMultiTouch = false
                        var lastSinglePointerId: PointerId? = down.id
                        var lastSinglePointerPos = downPos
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
                                wasMultiTouch = true
                                lastSinglePointerId = null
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
                                    val oldScale = zoomScale
                                    val newScale = (oldScale * zoomChange).coerceIn(1f, MAX_WEBTOON_ZOOM)
                                    val effectiveZoom = newScale / oldScale
                                    val centroid = event.calculateCentroid(useCurrent = true)
                                    val oldPanY = panY
                                    zoomScale = newScale
                                    val centroidPanX = (centroid.x - viewportW * 0.5f) * (1f - effectiveZoom) +
                                        (panX + panChange.x) * effectiveZoom
                                    panX = WebtoonStripPlanner.clampWebtoonPanX(
                                        panX = centroidPanX,
                                        viewportWidth = viewportW,
                                        zoomScale = newScale,
                                    )
                                    if (newScale <= 1.001f) {
                                        panY = 0f
                                    } else {
                                        val desiredDeltaY = (centroid.y - viewportH * 0.5f) * (1f - effectiveZoom) +
                                            panChange.y * effectiveZoom +
                                            oldPanY * (effectiveZoom - 1f)
                                        panY = WebtoonStripPlanner.clampWebtoonPanY(
                                            panY = oldPanY,
                                            viewportHeight = viewportH,
                                            zoomScale = newScale,
                                        )
                                        val remainingDeltaY = desiredDeltaY - (panY - oldPanY)
                                        applyZoomedVerticalDelta(remainingDeltaY, newScale)
                                    }
                                    event.changes.forEach { change ->
                                        if (change.positionChanged()) {
                                            change.consume()
                                        }
                                    }
                                }
                            } else {
                                val change = pressed.first()
                                if (wasMultiTouch || lastSinglePointerId != change.id) {
                                    wasMultiTouch = false
                                    lastSinglePointerId = change.id
                                    lastSinglePointerPos = change.position
                                    if (zoomScale > 1.01f && change.positionChanged()) {
                                        change.consume()
                                    }
                                } else {
                                    val delta = change.position - lastSinglePointerPos
                                    lastSinglePointerPos = change.position
                                    if (!hadMultiTouch && (change.position - downPos).getDistance() > touchSlop) {
                                        movedPastSlop = true
                                        pendingSingleTapJob?.cancel()
                                    }
                                    if (zoomScale > 1.01f && (movedPastSlop || hadMultiTouch)) {
                                        if (delta != Offset.Zero) {
                                            onHideHud()
                                            onDismissBubble()
                                            panX = WebtoonStripPlanner.clampWebtoonPanX(
                                                panX = panX + delta.x,
                                                viewportWidth = viewportW,
                                                zoomScale = zoomScale,
                                            )
                                            applyZoomedVerticalDelta(delta.y, zoomScale)
                                            change.consume()
                                        }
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
                                    animateZoomTo(1f, 0f, 0f)
                                } else {
                                    val targetZoom = DOUBLE_TAP_WEBTOON_ZOOM
                                    val targetPanX = WebtoonStripPlanner.computeDoubleTapPanX(
                                        tapX = downPos.x,
                                        viewportWidth = viewportW,
                                        targetZoom = targetZoom,
                                    )
                                    val targetPanY = WebtoonStripPlanner.computeDoubleTapPanY(
                                        tapY = downPos.y,
                                        viewportHeight = viewportH,
                                        targetZoom = targetZoom,
                                    )
                                    animateZoomTo(targetZoom, targetPanX, targetPanY)
                                }
                            } else if (latestActiveBubble != null) {
                                lastTapTimeMs = 0L
                                handleSingleTap(downPos)
                            } else {
                                lastTapTimeMs = now
                                lastTapOffset = downPos
                                pendingSingleTapJob?.cancel()
                                pendingSingleTapJob = coroutineScope.launch {
                                    delay(doubleTapTimeout)
                                    handleSingleTap(downPos)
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
                        translationY = panY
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
                        panY,
                        sidePaddingPx,
                        stripWidthPx,
                        pageGapPx,
                        pageDimensionsByPage,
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
                                panY = panY,
                                pageGapPx = pageGapPx,
                                pageDimensions = pageDimensionsByPage[activeBubble.pageIndex],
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
                        safeTopPx = safeTopPx,
                        safeBottomPx = safeBottomPx,
                    )
                }
            }
        }
    }
}

private fun sliceGapAfterPx(
    sliceIndexInList: Int,
    slices: List<WebtoonSlice>,
    pageGapPx: Float,
): Float {
    if (pageGapPx <= 0f) return 0f
    val slice = slices.getOrNull(sliceIndexInList) ?: return 0f
    val nextSlice = slices.getOrNull(sliceIndexInList + 1) ?: return 0f
    return if (nextSlice.pageIndex != slice.pageIndex) pageGapPx else 0f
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
    panY: Float,
    pageGapPx: Float,
    pageDimensions: PageDimensions?,
): ScreenRect {
    val info = listState.layoutInfo
    val pageItems = info.visibleItemsInfo.mapNotNull { item ->
        val slice = slices.getOrNull(item.index) ?: return@mapNotNull null
        if (slice.pageIndex == bubble.pageIndex) item to slice else null
    }
    if (pageItems.isEmpty()) {
        val pageSlice = slices.firstOrNull { it.pageIndex == bubble.pageIndex }
        val pageAspectWOverH = when {
            pageDimensions != null && pageDimensions.width > 0 && pageDimensions.height > 0 ->
                pageDimensions.width.toFloat() / pageDimensions.height.toFloat()
            pageSlice != null && pageSlice.srcWidth > 0 && pageSlice.srcHeight > 0 ->
                pageSlice.srcWidth.toFloat() / pageSlice.srcHeight.toFloat()
            else -> WebtoonStripPlanner.DEFAULT_FALLBACK_ASPECT_RATIO
        }.coerceIn(0.05f, 20f)
        val estPageH = stripWidthPx / pageAspectWOverH
        val rawW = ((bubble.normRight - bubble.normLeft) * stripWidthPx).coerceAtLeast(1f)
        val rawH = ((bubble.normBottom - bubble.normTop) * estPageH).coerceAtLeast(1f)
        val minDim = minOf(rawW, rawH)
        val minScale = if (minDim < 24f) 24f / minDim else 1f
        val maxScale = minOf((viewportW * 0.6f) / rawW, (viewportH * 0.4f) / rawH)
        val scale = if (maxScale < 1f) maxScale else minScale.coerceAtMost(maxScale)
        val estW = (rawW * scale).coerceAtLeast(1f)
        val estH = (rawH * scale).coerceAtLeast(1f)
        return ScreenRect(
            left = (viewportW - estW) * 0.5f,
            top = (viewportH - estH) * 0.45f,
            width = estW,
            height = estH,
        )
    }
    val (firstItem, firstSlice) = pageItems.first()
    val gapPx = sliceGapAfterPx(firstItem.index, slices, pageGapPx)
    val imageHeightPx = (firstItem.size.toFloat() - gapPx).coerceAtLeast(1f)
    val sliceNormSpan = (firstSlice.normBottom - firstSlice.normTop).coerceAtLeast(0.001f)
    val estimatedPageHeightPx = imageHeightPx / sliceNormSpan
    val estimatedPageTopInViewport =
        (firstItem.offset - info.viewportStartOffset) - firstSlice.normTop * estimatedPageHeightPx

    val rawW = ((bubble.normRight - bubble.normLeft) * stripWidthPx).coerceAtLeast(1f)
    val rawH = ((bubble.normBottom - bubble.normTop) * estimatedPageHeightPx).coerceAtLeast(1f)
    val minDim = minOf(rawW, rawH)
    val uniformScale = if (minDim < 24f) 24f / minDim else 1f
    val unzoomedW = rawW * uniformScale
    val unzoomedH = rawH * uniformScale
    val rawCx = sidePaddingPx + (bubble.normLeft + bubble.normRight) * 0.5f * stripWidthPx
    val rawCy = estimatedPageTopInViewport + (bubble.normTop + bubble.normBottom) * 0.5f * estimatedPageHeightPx
    val unzoomedLeft = rawCx - unzoomedW * 0.5f
    val unzoomedTop = rawCy - unzoomedH * 0.5f

    val screenLeft = (unzoomedLeft - viewportW * 0.5f) * zoomScale + viewportW * 0.5f + panX
    val screenTop = (unzoomedTop - viewportH * 0.5f) * zoomScale + viewportH * 0.5f + panY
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
