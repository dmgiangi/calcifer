package io.calcifer.hibi.demo

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.zIndex
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal enum class HibiWheelPlacement(val alignment: Alignment, val labelAlignment: Alignment.Horizontal) {
    TopStart(Alignment.TopStart, Alignment.Start),
    TopEnd(Alignment.TopEnd, Alignment.End),
    BottomStart(Alignment.BottomStart, Alignment.Start),
    BottomCenter(Alignment.BottomCenter, Alignment.CenterHorizontally),
    BottomEnd(Alignment.BottomEnd, Alignment.End);

    val atStart get() = this == TopStart || this == BottomStart
    val atTop get() = this == TopStart || this == TopEnd
    val centered get() = this == BottomCenter
    val inwardX get() = if (atStart) 1f else -1f
    val inwardY get() = if (atTop) 1f else -1f
}

internal typealias HibiWheelIcon = DrawScope.(Color) -> Unit

internal data class HibiWheelAnchor(
    val label: String,
    val tag: String,
    val placement: HibiWheelPlacement,
    val contentDescription: String? = null,
    val closeDescription: String? = null,
    val icon: HibiWheelIcon,
)

internal data class HibiWheelItem(
    val tag: String,
    val label: String,
    val selected: Boolean? = null,
    val role: Role = Role.Button,
    val icon: HibiWheelIcon? = null,
    val destructive: Boolean = false,
    val detail: String? = null,
    val contentDescription: String? = null,
    val enabled: Boolean = true,
    val action: () -> Unit,
)

internal data class HibiWheelCommands(val title: String, val items: List<HibiWheelItem?>)

/** Anchors a wheel inside a bounded BoxWithConstraints. The caller owns expansion state. */
@Composable
internal fun BoxWithConstraintsScope.HibiWheel(
    anchor: HibiWheelAnchor,
    colors: ShellColors,
    expanded: Boolean,
    items: List<HibiWheelItem>,
    anchorModifier: Modifier = Modifier,
    commands: HibiWheelCommands? = null,
    collapsedPrompt: String? = null,
    scrimAlpha: Float = 0.86f,
    onExpandedChange: (Boolean) -> Unit,
) {
    if (expanded) {
        WheelPopup(anchor, items, colors, maxWidth, maxHeight, scrimAlpha, commands) { onExpandedChange(false) }
    } else {
        val labelWidth = hibiWheelLabelWidth()
        val promptWidth = minOf(192.dp, (maxWidth - labelWidth - 8.dp).coerceAtLeast(cornerSlotWidth))
        WheelToggle(anchor, colors, expanded = false,
            modifier = anchorModifier.align(anchor.placement.alignment).padding(vertical = hibiWheelInset),
            collapsedPrompt = collapsedPrompt,
            labelWidth = if (collapsedPrompt == null) labelWidth else promptWidth,
        ) { onExpandedChange(true) }
    }
}

@Composable
private fun WheelPopup(
    anchor: HibiWheelAnchor, items: List<HibiWheelItem>, colors: ShellColors,
    width: Dp, height: Dp, scrimAlpha: Float, commands: HibiWheelCommands?, onDismiss: () -> Unit,
) {
    val placement = anchor.placement
    val commandsInset = wheelCommandsInset + if (items.size > wheelCapacity) hibiMinTouchTarget else 0.dp
    val commandRows = (commands?.items.orEmpty().size + 1) / 2
    val minimumHeight = if (commandRows == 0) 360.dp else commandsInset + wheelCommandHeight * commandRows + 40.dp
    val radial = width >= 300.dp && height >= minimumHeight && LocalDensity.current.fontScale <= 1.15f
    val anchorY = hibiWheelInset + cornerTouchSize / 2 + if (placement.atTop) 0.dp else cornerLabelHeight()
    val x = when {
        placement.centered -> width / 2
        placement.atStart -> cornerSlotWidth / 2
        else -> width - cornerSlotWidth / 2
    }
    // Only the centered half-circle needs room for targets on both sides of its pivot.
    val radius = if (placement.centered) (width / 2 - 8.dp - wheelClearance).coerceIn(0.dp, arcRadius) else arcRadius
    val y = if (placement.atTop) anchorY else height - anchorY
    val dismiss by rememberUpdatedState(onDismiss)
    val choose: (HibiWheelItem) -> Unit = { item ->
        dismiss()
        item.action()
    }
    Popup(Alignment.TopStart, onDismissRequest = onDismiss, properties = focusableMenu) {
        Box(Modifier.size(width, height).semantics { paneTitle = anchor.label }
            .pointerInput(Unit) { detectTapGestures { dismiss() } },
        ) {
            Box(Modifier.fillMaxSize().background(colors.canvas.copy(alpha = scrimAlpha)))
            if (radial) {
                if (items.isNotEmpty()) WheelArc(placement, items, colors, width, x, y, radius, choose)
                if (commands != null && commandRows > 0) {
                    val commandAnchor = if (placement.atTop) Alignment.TopStart else Alignment.BottomStart
                    WheelCommands(commands, colors, Modifier.align(commandAnchor).padding(
                        start = 4.dp, end = 4.dp,
                        top = if (placement.atTop) commandsInset else 0.dp,
                        bottom = if (placement.atTop) 0.dp else commandsInset,
                    ), choose)
                }
            } else {
                Box(Modifier.align(placement.alignment).padding(
                    top = if (placement.atTop) hibiWheelClearance() + 8.dp else 8.dp,
                    bottom = if (placement.atTop) 8.dp else hibiWheelClearance() + 8.dp,
                    start = 8.dp, end = 8.dp,
                )) {
                    val surface = if (commandRows > 0) Modifier.commandSurface(colors, anchor.label)
                        else Modifier.menuSurface(colors, anchor.label)
                    Column(Modifier.widthIn(max = 300.dp).then(surface).padding(8.dp)
                        .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        // Commands stay easy to find even when the choices require scrolling.
                        commands?.items.orEmpty().filterNotNull().forEach { item ->
                            WheelCommandButton(item, colors, Modifier.fillMaxWidth(), choose)
                        }
                        if (commandRows > 0 && items.isNotEmpty()) HibiAccentRule(colors)
                        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            items.forEach { item -> WheelRow(item, colors) { choose(item) } }
                        }
                    }
                }
            }
            WheelToggle(anchor, colors, expanded = true,
                modifier = Modifier.align(placement.alignment).padding(vertical = hibiWheelInset),
                collapsedPrompt = null, labelWidth = hibiWheelLabelWidth(), onClick = onDismiss,
            )
        }
    }
}

@Composable
private fun WheelCommands(
    commands: HibiWheelCommands, colors: ShellColors, modifier: Modifier, choose: (HibiWheelItem) -> Unit,
) {
    // Reserve each command slot independently of the arc contents.
    Column(modifier.widthIn(max = 400.dp).fillMaxWidth().commandSurface(colors, commands.title)) {
        commands.items.chunked(2).forEach { row ->
            Row(Modifier.fillMaxWidth().height(wheelCommandHeight), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                row.forEach { item ->
                    if (item == null) Spacer(Modifier.weight(1f))
                    else WheelCommandButton(item, colors, Modifier.weight(1f).fillMaxSize(), choose)
                }
            }
        }
    }
}

@Composable
private fun WheelCommandButton(item: HibiWheelItem, colors: ShellColors, modifier: Modifier, choose: (HibiWheelItem) -> Unit) {
    val variant = if (item.destructive) HibiButtonVariant.Danger else HibiButtonVariant.Quiet
    HibiButton(item.label, colors, modifier.testTag(item.tag), variant = variant, enabled = item.enabled) { choose(item) }
}

@Composable
private fun WheelArc(
    placement: HibiWheelPlacement, items: List<HibiWheelItem>, colors: ShellColors, width: Dp, x: Dp, y: Dp,
    radius: Dp, choose: (HibiWheelItem) -> Unit,
) {
    val visibleSlots = minOf(items.size, wheelCapacity)
    val overflow = items.size > visibleSlots
    val sweep = if (placement.centered) 180f else 90f
    // Divide the entire arc into equal slots, including the gap across the seam.
    val step = sweep / visibleSlots
    val period = items.size * step
    val bubbleRadius = hibiMinTouchTarget / 2
    // The bubble first touches the radial edge when radius * sin(angle) equals its own radius.
    val fadeAngle = (asin((bubbleRadius / radius).toDouble()) * 180 / PI).toFloat()
    val wheelX = placement.inwardX
    val labelWidth = if (placement.centered) minOf(wheelLabelWidth, radius * 0.8f) else wheelLabelWidth
    val itemTags = remember(items) { items.map(HibiWheelItem::tag) }
    var rotation by remember(itemTags) { mutableFloatStateOf(0f) }
    var settling by remember(itemTags) { mutableStateOf<Job?>(null) }
    var targetSlot by remember(itemTags) { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()
    fun settleTo(angle: Float, slot: Int? = null) {
        settling?.cancel()
        targetSlot = slot
        settling = scope.launch {
            animate(rotation, angle, animationSpec = tween(durationMillis = 180)) { value, _ ->
                rotation = value
            }
            rotation = angle % period
            targetSlot = null
        }
    }
    fun settleOnSlot(slot: Int) = settleTo(-slot * step, slot)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Box(Modifier.fillMaxSize().testTag("hibi-wheel-arc").selectableGroup()
        .pointerInput(placement, rtl, x, y, radius, itemTags) {
            fun inward(position: Offset) = Offset(
                ((if (rtl) size.width - position.x else position.x) - x.toPx()) * wheelX,
                (position.y - y.toPx()) * placement.inwardY,
            )
            fun angleOf(point: Offset): Float {
                val angle = (atan2(point.y, point.x) * (180 / PI)).toFloat()
                return if (placement.centered && angle < -90f) angle + 360f else angle
            }
            var dragging = false
            var lastAngle = 0f
            fun settleDrag() {
                if (!dragging) return
                if (overflow) {
                    settleOnSlot((-rotation / step).roundToInt())
                } else {
                    // Move the whole wheel just far enough to keep every choice tappable.
                    val displacement = rotation - (rotation / step).roundToInt() * step
                    val clearLimit = step / 2 - fadeAngle - 0.01f
                    val correction = displacement.coerceIn(-clearLimit, clearLimit) - displacement
                    if (correction != 0f) settleTo(rotation + correction)
                }
            }
            detectDragGestures(
                orientationLock = null,
                onDragStart = { down, _, _ ->
                    val point = inward(down.position)
                    lastAngle = angleOf(point)
                    dragging = lastAngle in -20f..(sweep + 20f) &&
                        abs(point.getDistance() - radius.toPx()) <= 64.dp.toPx()
                    if (dragging) {
                        settling?.cancel()
                        targetSlot = null
                    }
                },
                onDragEnd = { settleDrag() },
                onDragCancel = ::settleDrag,
            ) { change, _ ->
                if (dragging) {
                    val next = angleOf(inward(change.position))
                    val delta = (next - lastAngle + 540f) % 360f - 180f
                    rotation = (rotation + delta) % period
                    lastAngle = next
                }
            }
        },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val trackRadius = radius.toPx()
            val start = if (placement.atStart) 0f else 180f
            val trackSweep = if (placement.centered) sweep else sweep * wheelX * placement.inwardY
            fun track() = drawArc(
                lerp(colors.tint, colors.detail, 0.34f), start, trackSweep, useCenter = false,
                topLeft = Offset(x.toPx() - trackRadius, y.toPx() - trackRadius),
                size = Size(trackRadius * 2, trackRadius * 2), style = Stroke(1.dp.toPx()),
            )
            if (rtl) scale(-1f, 1f) { track() } else track()
        }
        val position = -rotation / step
        val firstSlot = floor(position + 0.5f).toInt()
        // Compose only the visible slots, in arc order even after wrapping.
        for (slot in firstSlot until firstSlot + visibleSlots) {
            val degrees = (slot + 0.5f - position) * step
            val opacity = (minOf(degrees, sweep - degrees) / fadeAngle).coerceIn(0f, 1f)
            if (opacity == 0f) continue
            val item = items[Math.floorMod(slot, items.size)]
            val radians = degrees * PI / 180
            val centerX = x + radius * (wheelX * cos(radians).toFloat())
            val centerY = y + radius * (placement.inwardY * sin(radians).toFloat())
            key(item.tag) {
                val labelShift = ((84f - degrees) / 20f).coerceIn(0f, 1f)
                val offset = if (placement.atTop) 24.dp * (wheelX * labelShift) else 0.dp
                val labelX = (centerX + offset - labelWidth / 2).coerceIn(4.dp, width - labelWidth - 4.dp)
                val labelTap: (() -> Unit)? = if (opacity == 1f && item.enabled) ({ choose(item) }) else null
                WheelText(item.label, wheelLabel(colors, item), labelWidth, opacity,
                    Modifier.offset(labelX, centerY + 26.dp), labelTap)
                item.detail?.let { detail ->
                    WheelText(detail, wheelLabel(colors, item).copy(color = colors.muted), labelWidth, opacity,
                        Modifier.offset(labelX, centerY + 42.dp), labelTap)
                }
                // Prefer an icon's full touch target when a neighbouring label crosses it.
                WheelBubble(item, colors, Modifier.offset(centerX - bubbleRadius, centerY - bubbleRadius).zIndex(1f)
                    .graphicsLayer { alpha = opacity }, interactive = opacity == 1f) { choose(item) }
            }
        }
        if (overflow) {
            val controlsAnchor = if (placement.atTop) Alignment.TopStart else Alignment.BottomStart
            Row(Modifier.align(controlsAnchor).padding(
                start = 16.dp,
                top = if (placement.atTop) overflowControlsInset else 0.dp,
                bottom = if (placement.atTop) 0.dp else overflowControlsInset,
            ), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HibiButton(hibiText("common.previous"), colors) { settleOnSlot((targetSlot ?: position.roundToInt()) - 1) }
                HibiButton(hibiText("common.next"), colors) { settleOnSlot((targetSlot ?: position.roundToInt()) + 1) }
            }
        }
    }
}

@Composable
private fun WheelText(
    text: String, style: TextStyle, width: Dp, opacity: Float, modifier: Modifier, onClick: (() -> Unit)?,
) {
    val click by rememberUpdatedState(onClick)
    val tap = if (onClick == null) Modifier else Modifier.pointerInput(Unit) { detectTapGestures { click?.invoke() } }
    // The icon provides the accessible target; only the visible label is an extra tap target.
    Box(modifier.width(width).graphicsLayer { alpha = opacity }.clearAndSetSemantics { },
        contentAlignment = Alignment.TopCenter,
    ) {
        BasicText(text, tap, style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun WheelBubble(item: HibiWheelItem, colors: ShellColors, modifier: Modifier, interactive: Boolean, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val focused by source.collectIsFocusedAsState()
    val fill = if (item.selected == true) colors.solid else colors.canvas
    val outline = when {
        item.selected == true -> null
        item.destructive -> colors.danger
        else -> colors.line
    }
    val iconColor = when {
        item.selected == true -> colors.onSolid
        item.destructive -> colors.danger
        else -> colors.detail
    }
    val bubble = modifier.size(hibiMinTouchTarget)
    val hitTarget = Modifier.testTag(item.tag).semantics {
        contentDescription = item.contentDescription ?: item.label
    }
    val action = if (!interactive) Modifier.clearAndSetSemantics { }
        else hitTarget.hibiButtonTarget(source, role = item.role, enabled = item.enabled, selected = item.selected, onClick = onClick)
    Box(
        bubble.then(action).wheelCircle(fill, outline, iconColor, pressed, focused),
        contentAlignment = Alignment.Center,
    ) {
        item.icon?.let { icon -> Glyph(Modifier.size(22.dp)) { icon(this, iconColor) } }
    }
}

@Composable
private fun WheelRow(item: HibiWheelItem, colors: ShellColors, onClick: () -> Unit) {
    val color = if (item.destructive) colors.danger else colors.detail
    val description = item.contentDescription
    val accessibility = if (description == null) Modifier else Modifier.semantics { contentDescription = description }
    Row(Modifier.fillMaxWidth().testTag(item.tag).then(accessibility)
        .hibiButtonSurface(colors, enabled = item.enabled, selected = item.selected, role = item.role, onClick = onClick)
        .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        item.icon?.let { icon -> Glyph(Modifier.size(24.dp)) { icon(this, color) } }
        val textSemantics = if (description == null) Modifier else Modifier.clearAndSetSemantics { }
        Column(Modifier.weight(1f).then(textSemantics)) {
            val labelStyle = hibiControlText(if (item.destructive) color else colors.ink)
            BasicText(item.label, style = if (item.selected == true) labelStyle.copy(fontWeight = FontWeight.Bold) else labelStyle)
            item.detail?.let { detail -> BasicText(detail, style = hibiControlText(colors.muted)) }
        }
    }
}

private fun wheelLabel(colors: ShellColors, item: HibiWheelItem) = TextStyle(
    color = if (item.destructive) colors.danger else colors.ink,
    fontSize = 12.sp, lineHeight = 16.sp, textAlign = TextAlign.Center,
    fontWeight = if (item.selected == true) FontWeight.Bold else FontWeight.Medium,
)

@Composable
private fun WheelToggle(
    anchor: HibiWheelAnchor, colors: ShellColors, expanded: Boolean, modifier: Modifier,
    collapsedPrompt: String?, labelWidth: Dp, onClick: () -> Unit,
) {
    val placement = anchor.placement
    val onOpen by rememberUpdatedState(onClick)
    val inwardX = placement.inwardX * if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
    val swipe = if (expanded) Modifier else Modifier.pointerInput(placement, inwardX) {
        val threshold = 18.dp.toPx()
        var drag = Offset.Zero
        var opened = false
        detectDragGestures(onDragStart = {
            drag = Offset.Zero
            opened = false
        }) { _, delta ->
            drag += delta
            if (!opened && drag.y * placement.inwardY >= threshold && (placement.centered || drag.x * inwardX >= threshold)) {
                opened = true
                onOpen()
            }
        }
    }
    val expansionDescription = hibiExpansionDescription(expanded)
    val closeLabel = if (expanded) hibiText("common.close") else null
    val description = if (expanded) anchor.closeDescription ?: closeLabel
        else anchor.contentDescription.takeIf { collapsedPrompt == null }
    CornerAction(
        colors, modifier.then(swipe).testTag(anchor.tag).semantics {
            stateDescription = expansionDescription
            if (description != null) contentDescription = description
        },
        label = closeLabel ?: collapsedPrompt ?: anchor.label,
        labelWidth = labelWidth,
        horizontalAlignment = placement.labelAlignment,
        expanded = expanded, hasDropdown = !expanded && collapsedPrompt != null,
        onClick = onClick,
    ) {
        if (expanded) {
            glyphPath(colors.detail, 6f, 6f, 18f, 18f)
            glyphPath(colors.detail, 18f, 6f, 6f, 18f)
        } else anchor.icon(this, colors.detail)
    }
}

@Composable
private fun CornerAction(
    colors: ShellColors,
    modifier: Modifier = Modifier,
    label: String,
    labelWidth: Dp,
    horizontalAlignment: Alignment.Horizontal,
    expanded: Boolean,
    hasDropdown: Boolean,
    onClick: () -> Unit,
    drawIcon: DrawScope.() -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val pressed by source.collectIsPressedAsState()
    Column(
        modifier.widthIn(min = cornerSlotWidth, max = labelWidth)
            .hibiButtonTarget(source, onClick = onClick),
        horizontalAlignment = horizontalAlignment,
    ) {
        // The label can grow without shifting the circle out of its slot.
        Box(Modifier.size(width = cornerSlotWidth, height = cornerTouchSize), contentAlignment = Alignment.Center) {
            val fill = if (expanded) colors.tint else colors.canvas
            val outline = if (expanded) colors.detail else colors.line
            Box(
                Modifier.size(cornerCircleSize).wheelCircle(fill, outline, colors.detail, pressed, focused),
                contentAlignment = Alignment.Center,
            ) {
                Glyph(Modifier.size(22.dp), drawIcon)
            }
        }
        Row(
            Modifier.widthIn(min = cornerSlotWidth, max = labelWidth).height(cornerLabelHeight()),
            horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                label, Modifier.widthIn(max = if (hasDropdown) labelWidth - 14.dp else labelWidth),
                style = TextStyle(color = colors.ink, fontSize = 12.sp, lineHeight = cornerLabelLine, fontWeight = FontWeight.SemiBold),
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (hasDropdown) {
                Glyph(Modifier.size(12.dp)) { glyphPath(colors.detail, 5f, 9f, 12f, 16f, 19f, 9f) }
            }
        }
    }
}

private fun Modifier.wheelCircle(fill: Color, outline: Color?, glyph: Color, pressed: Boolean, focused: Boolean): Modifier {
    val surface = background(if (pressed) lerp(fill, glyph, 0.14f) else fill, CircleShape)
    return when {
        focused -> surface.border(2.dp, glyph, CircleShape)
        outline != null -> surface.border(1.dp, outline, CircleShape)
        else -> surface
    }
}

@Composable
internal fun hibiWheelLabelWidth() = with(LocalDensity.current) { maxOf(64.dp, 48.sp.toDp()) }

@Composable
internal fun hibiWheelClearance() = hibiWheelInset + cornerTouchSize + cornerLabelHeight()

@Composable
private fun cornerLabelHeight() = with(LocalDensity.current) { maxOf(20.dp, cornerLabelLine.toDp() + 2.dp) }

private fun Modifier.commandSurface(colors: ShellColors, title: String) =
    background(colors.canvas).semantics { paneTitle = title }

private fun Modifier.menuSurface(colors: ShellColors, title: String) = clip(panelShape)
    .background(colors.canvas).border(1.dp, colors.line, panelShape).semantics { paneTitle = title }

private val panelShape = RoundedCornerShape(24.dp)
private val focusableMenu = PopupProperties(focusable = true, excludeFromSystemGesture = false)
internal val hibiWheelInset = 4.dp
private val cornerSlotWidth = hibiMinTouchTarget
private val cornerTouchSize = hibiMinTouchTarget
private val cornerCircleSize = 42.dp
private val cornerLabelLine = 16.sp
private val arcRadius = 152.dp
private val wheelClearance = 28.dp
private val overflowControlsInset = hibiWheelInset + cornerTouchSize / 2 + arcRadius + 56.dp
private val wheelCommandsInset = overflowControlsInset + 8.dp
private val wheelCommandHeight = 64.dp
private val wheelLabelWidth = 108.dp
private const val wheelCapacity = 4
