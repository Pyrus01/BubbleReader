package com.bubblereader.ui.reader

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Color as AndroidColor
import android.graphics.Paint
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import com.bubblereader.data.db.BubbleEntity
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

internal fun computeBubbleZoomOverlayBounds(
    origLeft: Float,
    origTop: Float,
    origWidth: Float,
    origHeight: Float,
    viewportWidth: Float,
    viewportHeight: Float,
    preferredMagnification: Float,
    safeTopPx: Float = viewportHeight * 0.09f,
    safeBottomPx: Float = viewportHeight * 0.09f,
): ScreenRect {
    val safeOrigW = origWidth.coerceAtLeast(1f)
    val safeOrigH = origHeight.coerceAtLeast(1f)
    val clampedTopInset = safeTopPx.coerceIn(0f, viewportHeight * 0.35f)
    val clampedBottomInset = safeBottomPx.coerceIn(0f, viewportHeight * 0.35f)
    val availableH = (viewportHeight - clampedTopInset - clampedBottomInset).coerceAtLeast(viewportHeight * 0.3f)
    val maxScaleW = (viewportWidth * 0.92f) / safeOrigW
    val maxScaleH = availableH / safeOrigH
    val targetScale = min(preferredMagnification, min(maxScaleW, maxScaleH)).coerceAtLeast(0.1f)

    val targetW = safeOrigW * targetScale
    val targetH = safeOrigH * targetScale

    val origCx = origLeft + safeOrigW / 2f
    val origCy = origTop + safeOrigH / 2f

    val minCx = targetW / 2f + viewportWidth * 0.04f
    val maxCx = viewportWidth - targetW / 2f - viewportWidth * 0.04f
    val targetCx = if (minCx <= maxCx) origCx.coerceIn(minCx, maxCx) else viewportWidth / 2f

    val minCy = clampedTopInset + targetH / 2f
    val maxCy = viewportHeight - clampedBottomInset - targetH / 2f
    val safeCenterY = clampedTopInset + (viewportHeight - clampedTopInset - clampedBottomInset) / 2f
    val targetCy = if (minCy <= maxCy) origCy.coerceIn(minCy, maxCy) else safeCenterY

    return ScreenRect(
        left = targetCx - targetW / 2f,
        top = targetCy - targetH / 2f,
        width = targetW,
        height = targetH,
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun BubbleZoomOverlay(
    pageBitmap: Bitmap,
    activeBubble: BubbleEntity,
    origLeft: Float,
    origTop: Float,
    origWidth: Float,
    origHeight: Float,
    viewportWidth: Float,
    viewportHeight: Float,
    preferredMagnification: Float,
    getCachedCutout: (Long) -> BubbleCutout?,
    extractCutout: suspend (Bitmap, BubbleEntity) -> BubbleCutout?,
    safeTopPx: Float = viewportHeight * 0.09f,
    safeBottomPx: Float = viewportHeight * 0.09f,
) {
    val density = LocalDensity.current
    val motionScheme = MaterialTheme.motionScheme

    var bubbleCutout by remember(pageBitmap, activeBubble.id) {
        mutableStateOf(getCachedCutout(activeBubble.id))
    }

    LaunchedEffect(pageBitmap, activeBubble.id) {
        if (bubbleCutout == null) {
            bubbleCutout = extractCutout(pageBitmap, activeBubble)
        }
    }

    val cutout = bubbleCutout
    if (cutout == null || cutout.cutoutBitmap.isRecycled) return

    val safeOrigW = origWidth.coerceAtLeast(1f)
    val safeOrigH = origHeight.coerceAtLeast(1f)
    val targetBounds = computeBubbleZoomOverlayBounds(
        origLeft = origLeft,
        origTop = origTop,
        origWidth = safeOrigW,
        origHeight = safeOrigH,
        viewportWidth = viewportWidth,
        viewportHeight = viewportHeight,
        preferredMagnification = preferredMagnification,
        safeTopPx = safeTopPx,
        safeBottomPx = safeBottomPx,
    )
    val targetW = targetBounds.width
    val targetH = targetBounds.height
    val targetScale = (targetW / safeOrigW).coerceAtLeast(0.1f)

    val origCx = origLeft + safeOrigW / 2f
    val origCy = origTop + safeOrigH / 2f
    val targetCx = targetBounds.left + targetW / 2f
    val targetCy = targetBounds.top + targetH / 2f

    val popProgress = remember(activeBubble.id) { Animatable(0f) }

    LaunchedEffect(activeBubble.id, cutout) {
        if (popProgress.value == 0f) {
            popProgress.animateTo(
                targetValue = 1f,
                animationSpec = motionScheme.defaultSpatialSpec(),
            )
        }
    }

    val t = popProgress.value
    val clampedT = t.coerceIn(0f, 1f)
    val currentScale = lerp(1f / targetScale, 1f, t)
    val currentCx = lerp(origCx, targetCx, t)
    val currentCy = lerp(origCy, targetCy, t)

    val targetWidthDp = with(density) { targetW.toDp() }
    val targetHeightDp = with(density) { targetH.toDp() }

    val cutoutImage = remember(cutout.cutoutBitmap) {
        cutout.cutoutBitmap.asImageBitmap()
    }

    if (cutout.isMasked) {
        val shadowBmp = cutout.shadowBitmap
        val shadowImage = remember(shadowBmp) {
            if (shadowBmp != null && !shadowBmp.isRecycled) shadowBmp.asImageBitmap() else null
        }
        val shadowWidthDp = targetWidthDp * (1f + cutout.shadowPadXRatio * 2f)
        val shadowHeightDp = targetHeightDp * (1f + cutout.shadowPadYRatio * 2f)

        Box(
            modifier = Modifier
                .size(targetWidthDp, targetHeightDp)
                .graphicsLayer {
                    transformOrigin = TransformOrigin.Center
                    translationX = currentCx - targetW / 2f
                    translationY = currentCy - targetH / 2f
                    scaleX = currentScale
                    scaleY = currentScale
                    clip = false
                },
        ) {
            if (shadowImage != null && clampedT > 0.01f) {
                Image(
                    bitmap = shadowImage,
                    contentDescription = null,
                    contentScale = ContentScale.FillBounds,
                    filterQuality = FilterQuality.Medium,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .requiredSize(shadowWidthDp, shadowHeightDp)
                        .graphicsLayer {
                            alpha = clampedT
                        },
                )
            }
            Image(
                bitmap = cutoutImage,
                contentDescription = "Focused speech bubble",
                contentScale = ContentScale.FillBounds,
                filterQuality = FilterQuality.High,
                modifier = Modifier.fillMaxSize(),
            )
        }
    } else {
        val cornerRadiusDp = 12.dp
        val cornerShape = remember { RoundedCornerShape(cornerRadiusDp) }
        val cornerRadiusPx = with(density) { cornerRadiusDp.toPx() }
        val elevationShadowPx = with(density) { (24.dp * clampedT).toPx() }
        val ambientBlurPx = with(density) { (26.dp * clampedT).toPx() }
        val ambientOffsetYPx = with(density) { (12.dp * clampedT).toPx() }
        val ambientSpreadPx = with(density) { (3.dp * clampedT).toPx() }
        val contactBlurPx = with(density) { (10.dp * clampedT).toPx() }
        val contactOffsetYPx = with(density) { (4.dp * clampedT).toPx() }
        val contactSpreadPx = with(density) { (1.dp * clampedT).toPx() }

        val ambientShadowPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG) }
        val contactShadowPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG) }
        val lastBlurRadii = remember { FloatArray(2) { -1f } }

        Box(
            modifier = Modifier
                .size(targetWidthDp, targetHeightDp)
                .graphicsLayer {
                    transformOrigin = TransformOrigin.Center
                    translationX = currentCx - targetW / 2f
                    translationY = currentCy - targetH / 2f
                    scaleX = currentScale
                    scaleY = currentScale
                    clip = false
                }
                .drawBehind {
                    if (clampedT > 0.01f) {
                        val safeAmbientBlur = ambientBlurPx.coerceAtLeast(1f)
                        if (abs(safeAmbientBlur - lastBlurRadii[0]) > 0.5f) {
                            ambientShadowPaint.maskFilter = BlurMaskFilter(safeAmbientBlur, BlurMaskFilter.Blur.NORMAL)
                            lastBlurRadii[0] = safeAmbientBlur
                        }
                        ambientShadowPaint.color = AndroidColor.argb(
                            (128f * clampedT).roundToInt().coerceIn(0, 255),
                            0,
                            0,
                            0,
                        )
                        val safeContactBlur = contactBlurPx.coerceAtLeast(1f)
                        if (abs(safeContactBlur - lastBlurRadii[1]) > 0.5f) {
                            contactShadowPaint.maskFilter = BlurMaskFilter(safeContactBlur, BlurMaskFilter.Blur.NORMAL)
                            lastBlurRadii[1] = safeContactBlur
                        }
                        contactShadowPaint.color = AndroidColor.argb(
                            (96f * clampedT).roundToInt().coerceIn(0, 255),
                            0,
                            0,
                            0,
                        )
                        val canvas = drawContext.canvas.nativeCanvas
                        canvas.drawRoundRect(
                            -ambientSpreadPx,
                            -ambientSpreadPx + ambientOffsetYPx,
                            size.width + ambientSpreadPx,
                            size.height + ambientSpreadPx + ambientOffsetYPx,
                            cornerRadiusPx,
                            cornerRadiusPx,
                            ambientShadowPaint,
                        )
                        canvas.drawRoundRect(
                            -contactSpreadPx,
                            -contactSpreadPx + contactOffsetYPx,
                            size.width + contactSpreadPx,
                            size.height + contactSpreadPx + contactOffsetYPx,
                            cornerRadiusPx,
                            cornerRadiusPx,
                            contactShadowPaint,
                        )
                    }
                },
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        shadowElevation = elevationShadowPx
                        ambientShadowColor = Color.Black
                        spotShadowColor = Color.Black
                        shape = cornerShape
                        clip = true
                    }
                    .border(
                        width = 1.dp,
                        color = Color.Black.copy(alpha = clampedT * 0.14f),
                        shape = cornerShape,
                    ),
            ) {
                Image(
                    bitmap = cutoutImage,
                    contentDescription = "Focused speech bubble",
                    contentScale = ContentScale.FillBounds,
                    filterQuality = FilterQuality.High,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}
