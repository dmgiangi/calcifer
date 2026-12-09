package io.calcifer.hibi.demo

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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.math.abs

/** Attach outside the scrollable modifier, or to a parent of the scroll viewport. */
@Composable
internal fun Modifier.hibiPullRefresh(
    enabled: Boolean,
    atTop: () -> Boolean,
    onRefresh: () -> Unit,
): Modifier {
    if (!enabled) return this
    val isAtTop by rememberUpdatedState(atTop)
    val refresh by rememberUpdatedState(onRefresh)
    val scroll = remember { RefreshScrollObserver() }

    return nestedScroll(scroll).pointerInput(scroll) {
        val threshold = 72.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (down.type != PointerType.Touch || !isAtTop()) return@awaitEachGesture
            scroll.hasDownwardOverscroll = false
            var draggingDown = false
            while (true) {
                val change = awaitPointerEvent(PointerEventPass.Final).changes.singleOrNull()
                    ?: break // A second finger cancels the pull.
                if (change.id != down.id) break
                val distance = change.position - down.position
                val verticalDown = distance.y > abs(distance.x)
                if (!change.pressed) {
                    // Compose marks its synthetic cancellation release as consumed.
                    if (change.changedToUp() && draggingDown && verticalDown && distance.y >= threshold &&
                        scroll.hasDownwardOverscroll && isAtTop()
                    ) {
                        refresh()
                    }
                    break
                }
                if (!draggingDown && distance.getDistance() >= viewConfiguration.touchSlop) {
                    if (!verticalDown || change.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis) {
                        break
                    }
                    draggingDown = true
                }
            }
        }
    }
}

// A child scrollable must have handled the drag and left downward motion at its edge.
// Neither this observer nor the pointer handler consumes events from any child.
private class RefreshScrollObserver : NestedScrollConnection {
    var hasDownwardOverscroll = false

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (source == NestedScrollSource.UserInput && available.y > 0f) hasDownwardOverscroll = true
        return Offset.Zero
    }
}

/** Include only while the foreground surface is refreshing. */
@Composable
internal fun HibiRefreshIndicator(colors: ShellColors) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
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
            HibiStatus("Refreshing…", colors, Modifier.testTag("hibi-refresh-indicator").semantics {
                progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
            })
        }
    }
}
