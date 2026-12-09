package io.calcifer.hibi.demo

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt

internal class HibiPullState {
    var fraction by mutableFloatStateOf(0f)
        private set

    fun track(fraction: Float) { this.fraction = fraction }
}

/** Attach outside the scrollable modifier, or to a parent of the scroll viewport. */
@Composable
internal fun Modifier.hibiPullRefresh(
    enabled: Boolean,
    atTop: () -> Boolean,
    allowUnconsumedDrag: Boolean = false,
    pull: HibiPullState? = null,
    onRefresh: () -> Unit,
): Modifier {
    if (!enabled) return this
    val isAtTop by rememberUpdatedState(atTop)
    val refresh by rememberUpdatedState(onRefresh)
    val scroll = remember { RefreshScrollObserver() }

    return nestedScroll(scroll).pointerInput(scroll, allowUnconsumedDrag, pull) {
        val slop = viewConfiguration.touchSlop
        val threshold = maxOf(72.dp.toPx(), slop + 1f)
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (down.type != PointerType.Touch || !isAtTop()) return@awaitEachGesture
            scroll.hasDownwardOverscroll = false
            scroll.revealsProgress = pull != null
            var draggingDown = false
            var draggedOnNonScrollableArea = false
            try {
                while (true) {
                    val change = awaitPointerEvent(PointerEventPass.Final).changes.singleOrNull()
                        ?: break // A second finger cancels the pull.
                    if (change.id != down.id) break
                    val distance = change.position - down.position
                    val verticalDown = distance.y > abs(distance.x)
                    if (!change.pressed) {
                        // Compose marks its synthetic cancellation release as consumed.
                        if (change.changedToUp() && draggingDown && verticalDown && distance.y >= threshold &&
                            (scroll.hasDownwardOverscroll || draggedOnNonScrollableArea) && isAtTop()
                        ) {
                            refresh()
                        }
                        break
                    }
                    if (!draggingDown && distance.getDistance() >= slop) {
                        if (!verticalDown || change.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis) {
                            break
                        }
                        draggingDown = true
                    }
                    // Screen headers and insets do not dispatch nested scroll.
                    if (allowUnconsumedDrag && draggingDown && !change.isConsumed &&
                        change.position.y > change.previousPosition.y
                    ) {
                        draggedOnNonScrollableArea = true
                    }
                    if (pull != null) {
                        val drag = if (draggingDown && verticalDown && isAtTop() &&
                            (scroll.hasDownwardOverscroll || draggedOnNonScrollableArea)
                        ) (distance.y - slop).coerceAtLeast(0f) else 0f
                        scroll.retractable = drag
                        pull.track((drag / (threshold - slop)).coerceIn(0f, 1f))
                    }
                }
            } finally {
                scroll.revealsProgress = false
                scroll.retractable = 0f
                pull?.track(0f)
            }
        }
    }
}

private class RefreshScrollObserver : NestedScrollConnection {
    var hasDownwardOverscroll = false
    var revealsProgress = false
    var retractable = 0f

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (!revealsProgress || source != NestedScrollSource.UserInput || available.y >= 0f) return Offset.Zero
        // Retract the gap before handing upward movement to the list.
        val closing = minOf(retractable, -available.y)
        retractable -= closing
        return Offset(0f, -closing)
    }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (source != NestedScrollSource.UserInput || available.y <= 0f) return Offset.Zero
        hasDownwardOverscroll = true
        // The page's reveal takes the place of the system stretch for this pull only.
        return if (revealsProgress) Offset(0f, available.y) else Offset.Zero
    }
}

/** Reserve only the visible part of the pill, without changing the user's scroll position. */
@Composable
internal fun HibiProgressReveal(pull: HibiPullState, message: HibiMessage?, colors: ShellColors, topGap: Dp = 0.dp) {
    val dragFraction = pull.fraction
    val pulling = dragFraction > 0f
    val target = if (pulling) dragFraction else if (message != null) 1f else 0f
    val visibleMessage = message ?: if (dragFraction == 1f) HibiMessage("common.release_to_refresh") else null
    val settle = tween<Float>(durationMillis = 180, easing = FastOutSlowInEasing)
    val fraction by animateFloatAsState(target, if (pulling) snap() else settle, label = "progress gap")
    val opacity by animateFloatAsState(if (visibleMessage == null) 0f else 1f,
        if (pulling) snap() else settle, label = "progress opacity")
    var lastMessage by remember { mutableStateOf(visibleMessage ?: HibiMessage("common.refreshing")) }
    SideEffect { if (visibleMessage != null) lastMessage = visibleMessage }
    if (target == 0f && fraction == 0f) return

    Layout(
        modifier = Modifier.fillMaxWidth().clipToBounds(),
        content = {
            val visibility = if (visibleMessage == null) Modifier.clearAndSetSemantics { hideFromAccessibility() } else Modifier
            HibiProgressIndicator(colors, hibiText(visibleMessage ?: lastMessage), visibility.graphicsLayer { alpha = opacity },
                announcing = message != null)
        },
    ) { measurables, constraints ->
        val pill = measurables.single().measure(constraints.copy(minHeight = 0))
        val space = ((pill.height + topGap.roundToPx()) * fraction).roundToInt()
        val height = constraints.constrainHeight(space)
        layout(pill.width, height) { pill.placeRelative(0, height - pill.height) }
    }
}

@Composable
internal fun HibiProgressIndicator(
    colors: ShellColors, label: String, modifier: Modifier = Modifier, announcing: Boolean = true,
) {
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Row(
            Modifier.background(colors.tint, CircleShape).padding(horizontal = 12.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Keep the indeterminate glyph static so the status needs no animation to be understood.
            Canvas(Modifier.size(14.dp)) {
                val stroke = 2.dp.toPx()
                val inset = stroke / 2
                drawArc(
                    color = colors.solid, startAngle = -90f, sweepAngle = 270f, useCenter = false,
                    topLeft = Offset(inset, inset), size = Size(size.width - stroke, size.height - stroke),
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
            }
            val progress = if (announcing) Modifier.testTag("hibi-refresh-indicator").semantics {
                progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
            } else Modifier
            HibiStatus(label, colors, progress, announce = announcing)
        }
    }
}
