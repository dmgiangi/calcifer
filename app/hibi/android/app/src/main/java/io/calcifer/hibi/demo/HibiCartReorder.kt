package io.calcifer.hibi.demo

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlinx.coroutines.delay

internal fun cartHeaderKey(id: String) = "cart:$id"

internal data class CartDropTarget(val cartId: String, val after: Boolean)

internal class HibiCartReorder {
    private data class Drag(val cartId: String, val startY: Float, val pointerY: Float)
    private var drag by mutableStateOf<Drag?>(null)
    val draggedId: String? get() = drag?.cartId
    val pointerY: Float? get() = drag?.pointerY

    fun track(cartId: String, startY: Float, pointerY: Float) { drag = Drag(cartId, startY, pointerY) }
    fun clear() { drag = null }

    fun target(list: LazyListState, cartIds: List<String>): CartDropTarget? {
        val (source, startY, y) = drag ?: return null
        val index = cartIds.indexOf(source)
        if (index < 0 || y == startY) return null
        val after = y > startY
        val headers = list.layoutInfo.visibleItemsInfo.mapNotNull { item ->
            val key = (item.key as? String)?.takeIf { it.startsWith("cart:") } ?: return@mapNotNull null
            val id = key.removePrefix("cart:")
            val other = cartIds.indexOf(id)
            val centerY = item.offset + item.size / 2f
            val crossed = if (after) other > index && y >= centerY else other in 0..<index && y <= centerY
            id.takeIf { crossed }
        }
        return (if (after) headers.lastOrNull() else headers.firstOrNull())?.let { CartDropTarget(it, after) }
    }
}

@Composable
internal fun Modifier.reorderCartHeaders(
    list: LazyListState, reorder: HibiCartReorder, cartIds: List<String>, enabled: Boolean,
    onMove: (String, String?) -> Unit,
): Modifier {
    val ids by rememberUpdatedState(cartIds)
    val move by rememberUpdatedState(onMove)
    val edge = with(LocalDensity.current) { 48.dp.toPx() }
    val maxScroll = with(LocalDensity.current) { 12.dp.toPx() }
    LaunchedEffect(reorder.draggedId, enabled) {
        while (enabled && reorder.draggedId != null) {
            delay(16)
            val y = reorder.pointerY ?: break
            val viewport = list.layoutInfo
            val above = (viewport.viewportStartOffset + edge - y).coerceIn(0f, edge)
            val below = (y - viewport.viewportEndOffset + edge).coerceIn(0f, edge)
            val distance = maxScroll * (below - above) / edge
            if (distance != 0f) list.scrollBy(distance)
        }
    }
    if (!enabled) return this
    return pointerInput(list, reorder) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val id = ids.firstOrNull { id ->
                list.layoutInfo.visibleItemsInfo.any { item ->
                    item.key == cartHeaderKey(id) && down.position.y >= item.offset && down.position.y < item.offset + item.size
                }
            } ?: return@awaitEachGesture
            val held = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
            var dragging = false
            try {
                // After a hold, claim the gesture before LazyColumn or swipe-to-delete sees it.
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.singleOrNull() ?: break
                    if (change.id != held.id || change.isConsumed) break
                    change.consume()
                    if (!change.pressed) {
                        val target = if (dragging) reorder.target(list, ids) else null
                        if (target != null) {
                            val remaining = ids - id
                            val anchor = if (target.after) target.cartId else remaining.getOrNull(remaining.indexOf(target.cartId) - 1)
                            move(id, anchor)
                        }
                        break
                    }
                    val delta = change.position - held.position
                    if (!dragging && abs(delta.y) > maxOf(viewConfiguration.touchSlop, abs(delta.x))) dragging = true
                    if (dragging) reorder.track(id, held.position.y, change.position.y)
                }
            } finally {
                reorder.clear()
            }
        }
    }
}
