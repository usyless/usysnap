package uk.usyless.usysnap.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Right-edge draggable fast scrollbar for the Mind Timeline that displays a floating
 * Material 3 Expressive date pill while dragging or fast-scrolling.
 *
 * Tracks per-item measured heights in pixels so thumb motion is 100% continuous and
 * monotonic during normal scrolling—zero snapping or jitter when items of varying
 * heights enter/leave the viewport.
 */
@Composable
fun TimelineFastScrollbar(
    listState: LazyListState,
    timelineStartIndex: Int,
    rowDateLabels: List<String>,
    layoutResetKey: Any = Unit,
    modifier: Modifier = Modifier,
) {
    val canScroll by remember {
        derivedStateOf { listState.canScrollForward || listState.canScrollBackward }
    }
    if (rowDateLabels.size < 2 || !canScroll) return

    val coroutineScope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current

    var isDragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }
    var recentlyActive by remember { mutableStateOf(false) }
    var lastHapticDate by remember { mutableStateOf<String?>(null) }

    // Cache measured pixel heights per LazyColumn index (non-state map to avoid recomposition loops)
    val measuredHeights = remember(layoutResetKey, rowDateLabels.size) { HashMap<Int, Int>() }

    val isScrolling = listState.isScrollInProgress
    LaunchedEffect(isScrolling, isDragging) {
        if (isScrolling || isDragging) {
            recentlyActive = true
        } else {
            delay(1_600L)
            recentlyActive = false
        }
    }

    val scrollMetrics by remember(timelineStartIndex, rowDateLabels.size, layoutResetKey) {
        derivedStateOf {
            val layout = listState.layoutInfo
            val visible = layout.visibleItemsInfo
            val totalItems = layout.totalItemsCount
            if (visible.isEmpty() || totalItems <= 1) {
                return@derivedStateOf ScrollMetrics(0f, 1f, 240, 0)
            }

            for (info in visible) {
                if (info.size > 0) {
                    measuredHeights[info.index] = info.size
                }
            }

            var measuredSum = 0L
            for (h in measuredHeights.values) {
                measuredSum += h
            }
            val measuredCount = measuredHeights.size.coerceAtLeast(1)
            val avgHeight = (measuredSum / measuredCount).toInt().coerceAtLeast(1)

            val spacing = layout.mainAxisItemSpacing
            val viewportHeight = (layout.viewportEndOffset - layout.viewportStartOffset).coerceAtLeast(1)
            val totalPadding = layout.beforeContentPadding + layout.afterContentPadding
            val unmeasuredCount = (totalItems - measuredHeights.size).coerceAtLeast(0)

            val estimatedTotalHeight = (
                measuredSum +
                    unmeasuredCount.toLong() * avgHeight.toLong() +
                    spacing.toLong() * (totalItems - 1).coerceAtLeast(0).toLong() +
                    totalPadding.toLong()
                ).toFloat()
            val maxScrollPx = (estimatedTotalHeight - viewportHeight.toFloat()).coerceAtLeast(1f)

            val firstIdx = listState.firstVisibleItemIndex
            val firstOffset = listState.firstVisibleItemScrollOffset
            var scrolledPx = firstOffset.toFloat()
            for (i in 0 until firstIdx) {
                scrolledPx += (measuredHeights[i] ?: avgHeight) + spacing
            }

            val fraction = when {
                !listState.canScrollBackward -> 0f
                !listState.canScrollForward -> 1f
                else -> (scrolledPx / maxScrollPx).coerceIn(0f, 1f)
            }
            ScrollMetrics(
                fraction = fraction,
                maxScrollPx = maxScrollPx,
                avgHeight = avgHeight,
                spacing = spacing,
            )
        }
    }

    val displayFraction = if (isDragging) dragFraction else scrollMetrics.fraction

    val activeDateLabel by remember(timelineStartIndex, rowDateLabels, displayFraction, isDragging) {
        derivedStateOf {
            if (isDragging) {
                val idx = (dragFraction * (rowDateLabels.size - 1)).roundToInt()
                    .coerceIn(0, rowDateLabels.lastIndex)
                rowDateLabels[idx]
            } else {
                val visible = listState.layoutInfo.visibleItemsInfo
                val firstTimelineVis = visible.firstOrNull { it.index >= timelineStartIndex }
                val rowIdx = if (firstTimelineVis != null) {
                    (firstTimelineVis.index - timelineStartIndex).coerceIn(0, rowDateLabels.lastIndex)
                } else {
                    0
                }
                rowDateLabels[rowIdx]
            }
        }
    }

    LaunchedEffect(activeDateLabel, isDragging) {
        if (isDragging && activeDateLabel != lastHapticDate) {
            if (lastHapticDate != null) {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            }
            lastHapticDate = activeDateLabel
        } else if (!isDragging) {
            lastHapticDate = null
        }
    }

    val thumbAlpha by animateFloatAsState(
        targetValue = when {
            isDragging -> 1f
            recentlyActive -> 0.92f
            else -> 0.30f
        },
        label = "scrollbarThumbAlpha",
    )
    val thumbWidth by animateDpAsState(
        targetValue = if (isDragging) 10.dp else 6.dp,
        label = "scrollbarThumbWidth",
    )

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .padding(vertical = 18.dp),
    ) {
        val trackHeightPx = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)
        val thumbHeightDp = 52.dp
        val thumbHeightPx = with(density) { thumbHeightDp.toPx() }
        val usableTrackPx = (trackHeightPx - thumbHeightPx).coerceAtLeast(1f)
        val thumbOffsetYPx = (displayFraction * usableTrackPx).roundToInt()

        fun jumpToPixelY(yPx: Float) {
            val frac = ((yPx - thumbHeightPx / 2f) / usableTrackPx).coerceIn(0f, 1f)
            dragFraction = frac
            val totalItems = listState.layoutInfo.totalItemsCount
            if (totalItems <= 0) return

            if (frac <= 0.005f) {
                coroutineScope.launch { listState.scrollToItem(0, 0) }
                return
            }

            val metrics = scrollMetrics
            val targetPx = frac * metrics.maxScrollPx
            var acc = 0f
            var targetIdx = 0
            var targetOffset = 0
            for (i in 0 until totalItems) {
                val step = ((measuredHeights[i] ?: metrics.avgHeight) + metrics.spacing).toFloat()
                if (acc + step > targetPx || i == totalItems - 1) {
                    targetIdx = i
                    targetOffset = (targetPx - acc).roundToInt().coerceAtLeast(0)
                    break
                }
                acc += step
            }
            coroutineScope.launch {
                listState.scrollToItem(targetIdx, targetOffset)
            }
        }

        // Floating Date Bubble aligned beside the thumb while dragging or fast-scrolling
        AnimatedVisibility(
            visible = isDragging || isScrolling,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(end = 26.dp)
                .offset { IntOffset(x = 0, y = thumbOffsetYPx.coerceAtLeast(0)) },
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                shadowElevation = 6.dp,
            ) {
                Text(
                    text = activeDateLabel,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                )
            }
        }

        // Right-edge draggable touch strip + visual pill thumb
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .fillMaxHeight()
                .width(28.dp)
                .pointerInput(timelineStartIndex, rowDateLabels.size, usableTrackPx, layoutResetKey) {
                    detectTapGestures { offset ->
                        recentlyActive = true
                        jumpToPixelY(offset.y)
                    }
                }
                .pointerInput(timelineStartIndex, rowDateLabels.size, usableTrackPx, layoutResetKey) {
                    detectVerticalDragGestures(
                        onDragStart = { startOffset ->
                            isDragging = true
                            jumpToPixelY(startOffset.y)
                        },
                        onDragEnd = {
                            isDragging = false
                        },
                        onDragCancel = {
                            isDragging = false
                        },
                        onVerticalDrag = { change, _ ->
                            change.consume()
                            jumpToPixelY(change.position.y)
                        },
                    )
                },
        ) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(end = 4.dp)
                    .offset { IntOffset(x = 0, y = thumbOffsetYPx) }
                    .width(thumbWidth)
                    .height(thumbHeightDp)
                    .alpha(thumbAlpha)
                    .clip(RoundedCornerShape(50))
                    .background(
                        if (isDragging) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    ),
            )
        }
    }
}

private data class ScrollMetrics(
    val fraction: Float,
    val maxScrollPx: Float,
    val avgHeight: Int,
    val spacing: Int,
)
