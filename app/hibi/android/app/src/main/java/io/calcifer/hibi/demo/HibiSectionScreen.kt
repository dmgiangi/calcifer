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
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyListState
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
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
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal enum class HibiSection(val key: String, val label: String, val title: String, val body: String) {
    SHOPPING("shopping", "Shopping", "", ""),
    TASKS("tasks", "Tasks", "Tasks for your space", "Keep track of what needs doing and what’s already done."),
    NOTES("notes", "Notes", "Notes for your space", "Jot down ideas and details you want everyone in this space to find."),
    ALARMS("alarms", "Alarms", "Alarms for your space", "Set reminders for the things you don’t want to miss."),
}

@Composable
internal fun HibiSectionScreen(
    view: HibiSpacesView,
    section: HibiSection,
    shopping: HibiShopping?,
    onSection: (HibiSection) -> Unit,
    onSpace: (String) -> Unit,
    onSpaceAction: (HibiSpaceAction) -> Unit,
    reloadMemberships: suspend () -> Boolean,
    refreshBlocked: Boolean,
    onTheme: () -> Unit,
    onSignOut: () -> Unit,
) {
    val activeSpaceLabel = view.activeSpace?.let(view::label)
    val hasActiveSpace = activeSpaceLabel != null
    val colors = hibiColors()
    val shoppingUi = if (shopping != null) remember(shopping) { HibiShoppingUi() } else null
    val shoppingList = if (shopping != null) remember(shopping) { LazyListState() } else null
    val sectionScroll = rememberScrollState()
    val pull = remember { HibiPullState() }
    val shoppingView = shopping?.view
    val openCart = shoppingUi?.openCart(shoppingView?.carts)
    val corners = CornerMenu.entries.filter {
        when (it) {
            CornerMenu.Sections -> hasActiveSpace
            CornerMenu.Actions -> shoppingUi != null
            else -> true
        }
    }
    var openMenu by remember { mutableStateOf<CornerMenu?>(null) }
    val menu = openMenu?.takeIf { it in corners }
    val closeMenu = { openMenu = null }
    val scope = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }
    val progressLabel = when {
        refreshBlocked || shoppingUi?.dialog != null -> null
        refreshing -> "Refreshing…"
        view.memberships == null && (view.membershipBusy || view.membershipMessage == null) -> "Loading spaces…"
        hasActiveSpace && section == HibiSection.SHOPPING && shoppingView?.carts == null && shoppingView?.message == null ->
            "Loading…"
        else -> null
    }
    val canRefresh = !refreshBlocked && shoppingUi?.dialog == null && !refreshing &&
        !view.membershipBusy && shoppingView?.busy != true
    fun requestRefresh(includeShopping: Boolean) {
        if (!canRefresh || refreshing) return
        refreshing = true
        scope.launch {
            try {
                if (reloadMemberships() && includeShopping) shopping?.refresh()
            } finally {
                refreshing = false
            }
        }
    }
    val refreshSpaces: () -> Unit = { requestRefresh(includeShopping = false) }
    val refreshShopping: () -> Unit = { requestRefresh(includeShopping = true) }
    val shoppingRefreshEnabled = shoppingList != null && canRefresh && menu == null
    BoxWithConstraints(
        Modifier.fillMaxSize().background(colors.canvas).windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = shellEdge),
    ) {
        val availableWidth = maxWidth
        val availableHeight = maxHeight
        val cornerClearance = cornerInset + cornerTouchSize + cornerLabelHeight()
        if (menu == null || menu == CornerMenu.Actions) {
            // Keep the corner controls above the full-page pull target.
            val cornerZIndex = if (menu == null) 1f else 0f
            corners.filter { it != menu }.forEach { corner ->
                WheelToggle(
                    corner, colors, false, Modifier.align(corner.alignment).zIndex(cornerZIndex).padding(vertical = cornerInset),
                    showSpacePrompt = !hasActiveSpace,
                    spacePromptWidth = minOf(192.dp, (availableWidth - cornerLabelWidth() - 8.dp).coerceAtLeast(cornerSlotWidth)),
                ) { openMenu = corner }
            }
        }

        val pagePull = Modifier.hibiPullRefresh(
            enabled = canRefresh && menu == null,
            atTop = { !(shoppingList?.canScrollBackward ?: sectionScroll.canScrollBackward) },
            allowUnconsumedDrag = true,
            pull = pull,
            onRefresh = if (shoppingList != null) refreshShopping else refreshSpaces,
        )
        Column(Modifier.fillMaxSize().then(pagePull), horizontalAlignment = Alignment.CenterHorizontally) {
            if (activeSpaceLabel != null) {
                SectionHeader(activeSpaceLabel, section, colors, refreshShopping.takeIf { shoppingRefreshEnabled })
            } else {
                Spacer(Modifier.height(cornerClearance))
            }
            val gutter = if (availableWidth < 480.dp) 4.dp else 16.dp
            val page = Modifier.weight(1f).padding(horizontal = gutter).widthIn(max = 600.dp).fillMaxWidth()
            Column(page) {
                HibiProgressReveal(pull, progressLabel, colors, topGap = if (hasActiveSpace) 8.dp else 0.dp)
                val body = Modifier.weight(1f).fillMaxWidth()
                if (shopping != null && shoppingUi != null && shoppingList != null) {
                    HibiShoppingScreen(
                        shopping, shoppingUi, colors, body, shoppingList,
                        onRefresh = refreshShopping, canRefresh = shoppingRefreshEnabled, refreshing = refreshing,
                    ) {
                        MembershipFeedback(view, colors, refreshSpaces, refreshing)
                    }
                } else {
                    Column(
                        body.testTag("hibi-content-refresh")
                            .verticalScroll(sectionScroll)
                            .padding(top = if (hasActiveSpace) 24.dp else 8.dp, bottom = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        SectionContent(view, section, colors, onSpaceAction, refreshSpaces, refreshing)
                    }
                }
            }
            if (hasActiveSpace) Spacer(Modifier.height(cornerClearance))
        }
        if (menu != null) {
            val items = when (menu) {
                CornerMenu.Spaces -> view.memberships.orEmpty().map { space ->
                    WheelItem("hibi-space-${space.id}", view.label(space), view.activeId == space.id, Role.RadioButton) {
                        onSpace(space.id)
                    }
                }
                CornerMenu.Account -> listOf(
                    WheelItem("hibi-open-theme", "Theme", action = onTheme),
                    WheelItem("hibi-sign-out", "Sign out", destructive = true, action = onSignOut),
                )
                CornerMenu.Sections -> HibiSection.entries.map { destination ->
                    WheelItem("hibi-section-${destination.key}", destination.label, destination == section, Role.Tab, destination) {
                        onSection(destination)
                    }
                }
                CornerMenu.Actions -> listOf(
                    WheelItem("hibi-shopping-new-cart", "New cart") { shoppingUi?.newCart() },
                    WheelItem("hibi-shopping-add-item", "Add item", detail = openCart?.let { "in ${it.name}" }) {
                        shoppingUi?.addItem(openCart)
                    },
                )
            }
            val spaceCommands = if (menu == CornerMenu.Spaces) {
                fun command(action: HibiSpaceAction): WheelItem? {
                    if (action.scoped && !hasActiveSpace) return null
                    return WheelItem(action.tag, action.label, destructive = action == HibiSpaceAction.Leave,
                        enabled = action.scoped || !view.membershipBusy) { onSpaceAction(action) }
                }
                listOf(
                    command(HibiSpaceAction.Create), command(HibiSpaceAction.Join),
                    command(HibiSpaceAction.Invite), command(HibiSpaceAction.Invitations),
                    WheelItem("hibi-space-refresh", "Refresh spaces", enabled = canRefresh, action = refreshSpaces),
                    command(HibiSpaceAction.Leave),
                )
            } else emptyList()
            key(menu) { CornerWheel(menu, items, colors, availableWidth, availableHeight, closeMenu, spaceCommands) }
        }
    }
}

@Composable
private fun SectionHeader(space: String, section: HibiSection, colors: ShellColors, refreshShopping: (() -> Unit)?) {
    Box(
        Modifier.fillMaxWidth().padding(top = cornerInset).padding(horizontal = cornerLabelWidth())
            .heightIn(min = cornerTouchSize),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.widthIn(max = 400.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            // In Shopping the two line boxes already leave the desired optical gap between their text.
            verticalArrangement = Arrangement.spacedBy(if (section == HibiSection.SHOPPING) 0.dp else 2.dp),
        ) {
            BasicText(
                space, Modifier.testTag("hibi-current-space").semantics { liveRegion = LiveRegionMode.Polite },
                TextStyle(color = colors.muted, fontSize = 13.sp, lineHeight = 16.sp, textAlign = TextAlign.Center),
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            BasicText(
                section.label, Modifier.testTag("hibi-current-section").semantics {
                    heading()
                    if (refreshShopping != null) {
                        customActions = listOf(CustomAccessibilityAction("Refresh shopping") { refreshShopping(); true })
                    }
                },
                hibiTitleStyle(colors, TextAlign.Center),
            )
        }
    }
}

@Composable
private fun SectionContent(
    view: HibiSpacesView,
    section: HibiSection,
    colors: ShellColors,
    onSpaceAction: (HibiSpaceAction) -> Unit,
    onRefresh: () -> Unit,
    refreshing: Boolean,
) {
    val message = view.membershipMessage
    val memberships = view.memberships
    if (view.activeSpace != null) {
        if (section != HibiSection.SHOPPING) SectionPreview(section, colors)
    } else {
        Column(Modifier.fillMaxWidth().padding(top = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when {
                memberships == null -> if (message != null && !view.membershipBusy) {
                    ContentHeading("Could not load spaces", colors)
                    BodyText(message, colors, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    HibiButton("Retry", colors, variant = HibiButtonVariant.Quiet, onClick = onRefresh)
                }
                memberships.isEmpty() -> {
                    ContentHeading("Make a space for what matters", colors)
                    BodyText("Start a space on your own, or join one with an invitation.", colors)
                    Spacer(Modifier.height(4.dp))
                    HibiButton("Create a space", colors, variant = HibiButtonVariant.Primary, enabled = !view.membershipBusy) {
                        onSpaceAction(HibiSpaceAction.Create)
                    }
                    HibiButton("I have an invitation", colors, enabled = !view.membershipBusy) {
                        onSpaceAction(HibiSpaceAction.Join)
                    }
                }
                else -> {
                    ContentHeading("Choose a space", colors)
                    BodyText("Use the space picker above to choose where you want to work.", colors)
                }
            }
        }
    }
    MembershipFeedback(view, colors, onRefresh, refreshing)
}

@Composable
private fun MembershipFeedback(view: HibiSpacesView, colors: ShellColors, onRefresh: () -> Unit, refreshing: Boolean) {
    if (view.memberships != null && !refreshing) {
        if (view.membershipBusy) {
            BodyText("Updating memberships…", colors, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        } else if (view.membershipMessage != null) {
            BodyText(view.membershipMessage, colors, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            HibiButton("Retry", colors, variant = HibiButtonVariant.Quiet, onClick = onRefresh)
        }
    }
}

@Composable
private fun SectionPreview(section: HibiSection, colors: ShellColors) {
    Column(
        Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(116.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) {
                drawCircle(colors.tint.copy(alpha = 0.64f), radius = 55.dp.toPx())
                val cardSize = Size(62.dp.toPx(), 74.dp.toPx())
                val corner = CornerRadius(12.dp.toPx())
                val point = center - Offset(cardSize.width / 2, cardSize.height / 2)
                rotate(13f) {
                    drawRoundRect(colors.tint, point + Offset(8.dp.toPx(), 0f), cardSize, corner)
                }
                rotate(-9f) {
                    drawRoundRect(colors.paper, point, cardSize, corner)
                    drawRoundRect(colors.detail.copy(alpha = 0.43f), point, cardSize, corner, style = Stroke(1.dp.toPx()))
                }
                drawCircle(colors.detail.copy(alpha = 0.45f), 2.dp.toPx(), center + Offset(-50.dp.toPx(), 30.dp.toPx()))
            }
            SectionGlyph(section, colors.detail, Modifier.size(36.dp).offset(x = (-2).dp))
        }
        ContentHeading(section.title, colors, align = TextAlign.Center)
        BodyText(section.body, colors, Modifier.widthIn(max = 310.dp), align = TextAlign.Center)
        BasicText(
            "Not available yet",
            Modifier.background(colors.tint, CircleShape).padding(horizontal = 12.dp, vertical = 6.dp),
            TextStyle(color = colors.detail, fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
        )
    }
}

private enum class CornerMenu(val title: String, val tag: String, val atStart: Boolean, val atTop: Boolean) {
    Spaces("Spaces", "hibi-space-picker", true, true),
    Account("Account", "hibi-account", false, true),
    Sections("Sections", "hibi-sections-toggle", false, false),
    Actions("Actions", "hibi-shopping-actions-toggle", false, false);

    val alignment get() = when (this) {
        Spaces -> Alignment.TopStart
        Account -> Alignment.TopEnd
        Sections -> Alignment.BottomCenter
        Actions -> Alignment.BottomEnd
    }
    val centered get() = this == Sections
    val inwardX get() = if (atStart) 1f else -1f
    val inwardY get() = if (atTop) 1f else -1f
}

private data class WheelItem(
    val tag: String,
    val label: String,
    val selected: Boolean? = null,
    val role: Role = Role.Button,
    val section: HibiSection? = null,
    val destructive: Boolean = false,
    val detail: String? = null,
    val enabled: Boolean = true,
    val action: () -> Unit,
)

@Composable
private fun CornerWheel(
    menu: CornerMenu, items: List<WheelItem>, colors: ShellColors,
    width: Dp, height: Dp, onDismiss: () -> Unit, spaceCommands: List<WheelItem?>,
) {
    val commandsTop = spaceCommandsTop + if (items.size > wheelCapacity) hibiMinTouchTarget else 0.dp
    val minimumHeight = if (spaceCommands.isEmpty()) 360.dp else commandsTop + spaceCommandHeight * 3 + 40.dp
    val radial = width >= 300.dp && height >= minimumHeight && LocalDensity.current.fontScale <= 1.15f
    val anchorY = cornerInset + cornerTouchSize / 2 + if (menu.atTop) 0.dp else cornerLabelHeight()
    val x = when {
        menu.centered -> width / 2
        menu.atStart -> cornerSlotWidth / 2
        else -> width - cornerSlotWidth / 2
    }
    // Only the centered half-circle needs room for targets on both sides of its pivot.
    val radius = if (menu.centered) (width / 2 - 8.dp - wheelClearance).coerceIn(0.dp, arcRadius) else arcRadius
    val y = if (menu.atTop) anchorY else height - anchorY
    val dismiss by rememberUpdatedState(onDismiss)
    val choose: (WheelItem) -> Unit = { item ->
        dismiss()
        item.action()
    }
    Popup(Alignment.TopStart, onDismissRequest = onDismiss, properties = focusableMenu) {
        Box(Modifier.size(width, height).semantics { paneTitle = menu.title }
            .pointerInput(Unit) { detectTapGestures { dismiss() } },
        ) {
            Box(Modifier.fillMaxSize().background(colors.canvas.copy(alpha = if (menu == CornerMenu.Actions) 0.72f else 0.86f)))
            if (radial) {
                if (items.isNotEmpty()) WheelArc(menu, items, colors, width, x, y, radius, choose)
                if (spaceCommands.isNotEmpty()) {
                    SpaceCommands(spaceCommands, colors,
                        Modifier.align(Alignment.TopStart).padding(start = 4.dp, end = 4.dp, top = commandsTop), choose)
                }
            } else {
                Box(Modifier.align(menu.alignment).padding(
                    top = if (menu.atTop) cornerInset + cornerTouchSize + cornerLabelHeight() + 8.dp else 8.dp,
                    bottom = if (menu.atTop) 8.dp else cornerInset + cornerTouchSize + cornerLabelHeight() + 8.dp,
                    start = 8.dp, end = 8.dp,
                )) {
                    val surface = if (spaceCommands.isNotEmpty()) Modifier.spaceActionSurface(colors, menu.title)
                        else Modifier.menuSurface(colors, menu.title)
                    Column(Modifier.widthIn(max = 300.dp).then(surface).padding(8.dp)
                        .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        // Commands stay easy to find even when many memberships require scrolling.
                        spaceCommands.filterNotNull().forEach { item ->
                            SpaceCommandButton(item, colors, Modifier.fillMaxWidth(), choose)
                        }
                        if (spaceCommands.isNotEmpty() && items.isNotEmpty()) HibiAccentRule(colors)
                        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            items.forEach { item -> WheelRow(item, colors) { choose(item) } }
                        }
                    }
                }
            }
            WheelToggle(menu, colors, true, Modifier.align(menu.alignment).padding(vertical = cornerInset), onClick = onDismiss)
        }
    }
}

@Composable
private fun SpaceCommands(
    commands: List<WheelItem?>, colors: ShellColors, modifier: Modifier, choose: (WheelItem) -> Unit,
) {
    // Reserve each slot independently of the arc contents and active membership.
    Column(modifier.widthIn(max = 400.dp).fillMaxWidth().spaceActionSurface(colors, "Space actions")) {
        commands.chunked(2).forEach { row ->
            Row(Modifier.fillMaxWidth().height(spaceCommandHeight), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                row.forEach { item ->
                    if (item == null) Spacer(Modifier.weight(1f))
                    else SpaceCommandButton(item, colors, Modifier.weight(1f).fillMaxSize(), choose)
                }
            }
        }
    }
}

@Composable
private fun SpaceCommandButton(item: WheelItem, colors: ShellColors, modifier: Modifier, choose: (WheelItem) -> Unit) {
    val variant = if (item.destructive) HibiButtonVariant.Danger else HibiButtonVariant.Quiet
    HibiButton(item.label, colors, modifier.testTag(item.tag), variant = variant, enabled = item.enabled) { choose(item) }
}

@Composable
private fun WheelArc(
    menu: CornerMenu, items: List<WheelItem>, colors: ShellColors, width: Dp, x: Dp, y: Dp,
    radius: Dp, choose: (WheelItem) -> Unit,
) {
    val overflow = items.size > wheelCapacity
    val sweep = if (menu.centered) 180f else 90f
    val minAngle = if (menu.centered) 8f else 0f
    val step = if (menu.centered) 50f else 26f
    val firstAngle = if (menu.centered) 15f else 6f
    val maxAngle = (sweep - minAngle - (items.size - 1) * step).coerceAtLeast(minAngle)
    val wheelX = menu.inwardX
    val labelWidth = if (menu.centered) minOf(wheelLabelWidth, radius * 0.8f) else wheelLabelWidth
    val itemTags = remember(items) { items.map(WheelItem::tag) }
    // A short wheel still moves as a group. An overflowing wheel measures its position in slots.
    var rotation by remember(itemTags) { mutableFloatStateOf(when {
        overflow -> 0f
        !menu.centered -> maxAngle / 2
        items.size == 2 -> 42f
        else -> firstAngle
    }) }
    var settling by remember(itemTags) { mutableStateOf<Job?>(null) }
    var targetSlot by remember(itemTags) { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()
    fun settleTo(slot: Int) {
        settling?.cancel()
        targetSlot = slot
        settling = scope.launch {
            animate(rotation, slot * step, animationSpec = tween(durationMillis = 180)) { value, _ ->
                rotation = value
            }
            rotation = Math.floorMod(slot, items.size) * step
            targetSlot = null
        }
    }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Box(Modifier.fillMaxSize().testTag("hibi-wheel-arc").selectableGroup()
        .pointerInput(menu, rtl, x, y, radius, itemTags) {
            fun inward(position: Offset) = Offset(
                ((if (rtl) size.width - position.x else position.x) - x.toPx()) * wheelX,
                (position.y - y.toPx()) * menu.inwardY,
            )
            fun angleOf(point: Offset): Float {
                val angle = (atan2(point.y, point.x) * (180 / PI)).toFloat()
                return if (menu.centered && angle < -90f) angle + 360f else angle
            }
            var dragging = false
            var lastAngle = 0f
            fun settleDrag() {
                if (dragging && overflow) settleTo((rotation / step).roundToInt())
            }
            detectDragGestures(
                onDragStart = { position ->
                    val point = inward(position)
                    lastAngle = angleOf(point)
                    dragging = lastAngle in -20f..(sweep + 20f) &&
                        abs(point.getDistance() - radius.toPx()) <= 64.dp.toPx()
                    if (dragging) {
                        settling?.cancel()
                        targetSlot = null
                    }
                },
                onDragEnd = ::settleDrag,
                onDragCancel = ::settleDrag,
            ) { change, _ ->
                if (dragging) {
                    val next = angleOf(inward(change.position))
                    val delta = (next - lastAngle + 540f) % 360f - 180f
                    rotation = if (overflow) rotation - delta else (rotation + delta).coerceIn(minAngle, maxAngle)
                    lastAngle = next
                }
            }
        },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val trackRadius = radius.toPx()
            val start = if (menu.atStart && !menu.centered) 0f else 180f
            val trackSweep = if (menu.centered) sweep else sweep * wheelX * menu.inwardY
            fun track() = drawArc(
                lerp(colors.tint, colors.detail, 0.34f), start, trackSweep, useCenter = false,
                topLeft = Offset(x.toPx() - trackRadius, y.toPx() - trackRadius),
                size = Size(trackRadius * 2, trackRadius * 2), style = Stroke(1.dp.toPx()),
            )
            if (rtl) scale(-1f, 1f) { track() } else track()
        }
        val position = rotation / step
        val first = floor(position).toInt()
        val phase = position - first
        val slots = if (overflow) 0..wheelCapacity else items.indices
        for (slot in slots) {
            // Cross the arc ends one at a time, so at most four choices are visible or actionable.
            val opacity = when {
                !overflow -> 1f
                slot == 0 -> (1f - 2 * phase).coerceAtLeast(0f)
                slot == wheelCapacity -> (2 * phase - 1f).coerceAtLeast(0f)
                else -> 1f
            }
            if (opacity == 0f) continue
            val index = if (overflow) Math.floorMod(first + slot, items.size) else slot
            val item = items[index]
            val degrees = if (overflow) firstAngle + (slot - phase) * step else rotation + slot * step
            val radians = (if (menu.centered) degrees.coerceIn(0f, sweep) else degrees) * PI / 180
            val centerX = x + radius * (wheelX * cos(radians).toFloat())
            val centerY = y + radius * (menu.inwardY * sin(radians).toFloat())
            key(item.tag) {
                val labelShift = ((84f - degrees) / 20f).coerceIn(0f, 1f)
                val offset = if (menu.atTop) 24.dp * (wheelX * labelShift) else 0.dp
                val labelX = (centerX + offset - labelWidth / 2).coerceIn(4.dp, width - labelWidth - 4.dp)
                val labelTap: (() -> Unit)? = if (opacity == 1f && item.enabled) ({ choose(item) }) else null
                WheelText(item.label, wheelLabel(colors, item), labelWidth, opacity,
                    Modifier.offset(labelX, centerY + 26.dp), labelTap)
                item.detail?.let { detail ->
                    WheelText(detail, wheelLabel(colors, item).copy(color = colors.muted), labelWidth, opacity,
                        Modifier.offset(labelX, centerY + 42.dp), labelTap)
                }
                // Prefer an icon's full touch target when a neighbouring label crosses it.
                WheelBubble(item, colors, Modifier.offset(centerX - 24.dp, centerY - 24.dp).zIndex(1f)
                    .graphicsLayer { alpha = opacity }, interactive = opacity == 1f) { choose(item) }
            }
        }
        if (overflow) {
            Row(Modifier.align(Alignment.TopStart).padding(start = 16.dp, top = overflowActionsTop),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HibiButton("Previous", colors) { settleTo((targetSlot ?: position.roundToInt()) - 1) }
                HibiButton("Next", colors) { settleTo((targetSlot ?: position.roundToInt()) + 1) }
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
private fun WheelBubble(item: WheelItem, colors: ShellColors, modifier: Modifier, interactive: Boolean, onClick: () -> Unit) {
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
        contentDescription = item.detail?.let { "${item.label} $it" } ?: item.label
    }
    val action = if (!interactive) Modifier.clearAndSetSemantics { }
        else hitTarget.hibiButtonTarget(source, role = item.role, enabled = item.enabled, selected = item.selected, onClick = onClick)
    Box(
        bubble.then(action).wheelCircle(fill, outline, iconColor, pressed, focused),
        contentAlignment = Alignment.Center,
    ) {
        WheelGlyph(item, iconColor, Modifier.size(22.dp))
    }
}

@Composable
private fun WheelRow(item: WheelItem, colors: ShellColors, onClick: () -> Unit) {
    val color = if (item.destructive) colors.danger else colors.detail
    Row(Modifier.fillMaxWidth().testTag(item.tag)
        .hibiButtonSurface(colors, enabled = item.enabled, selected = item.selected, role = item.role, onClick = onClick)
        .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        WheelGlyph(item, color, Modifier.size(24.dp))
        Column(Modifier.weight(1f)) {
            val labelStyle = hibiControlText(if (item.destructive) color else colors.ink)
            BasicText(item.label, style = if (item.selected == true) labelStyle.copy(fontWeight = FontWeight.Bold) else labelStyle)
            item.detail?.let { detail -> BasicText(detail, style = hibiControlText(colors.muted)) }
        }
    }
}

private fun wheelLabel(colors: ShellColors, item: WheelItem) = TextStyle(
    color = if (item.destructive) colors.danger else colors.ink,
    fontSize = 12.sp, lineHeight = 16.sp, textAlign = TextAlign.Center,
    fontWeight = if (item.selected == true) FontWeight.Bold else FontWeight.Medium,
)

@Composable
private fun WheelGlyph(item: WheelItem, color: Color, modifier: Modifier) {
    if (item.section != null) {
        SectionGlyph(item.section, color, modifier)
    } else Glyph(modifier) {
        when (item.tag) {
            "hibi-open-theme" -> {
                drawRoundRect(color, Offset(4f, 5f), Size(16f, 14f), CornerRadius(3f), style = glyphStroke)
                for (x in listOf(8f, 12f, 16f)) drawCircle(color, radius = 1f, center = Offset(x, 12f))
            }
            "hibi-sign-out" -> {
                glyphPath(color, 11f, 4f, 5f, 4f, 5f, 20f, 11f, 20f)
                glyphPath(color, 10f, 12f, 21f, 12f)
                glyphPath(color, 17f, 8f, 21f, 12f, 17f, 16f)
            }
            "hibi-shopping-new-cart" -> shoppingCartGlyph(color, add = true)
            "hibi-shopping-add-item" -> {
                glyphPath(color, 3f, 6f, 14f, 6f)
                glyphPath(color, 3f, 12f, 11f, 12f)
                glyphPath(color, 3f, 18f, 8f, 18f)
                glyphPath(color, 13f, 14f, 21f, 14f)
                glyphPath(color, 17f, 10f, 17f, 18f)
            }
            else -> spaceGlyph(color)
        }
    }
}

private fun DrawScope.spaceGlyph(color: Color) {
    drawRoundRect(color, Offset(4f, 7f), Size(12f, 12f), CornerRadius(3f), style = glyphStroke)
    glyphPath(color, 9f, 4f, 16f, 4f, 20f, 8f, 20f, 15f)
}

@Composable
private fun WheelToggle(
    menu: CornerMenu, colors: ShellColors, expanded: Boolean, modifier: Modifier = Modifier,
    showSpacePrompt: Boolean = false, spacePromptWidth: Dp = 64.dp, onClick: () -> Unit,
) {
    val onOpen by rememberUpdatedState(onClick)
    val inwardX = menu.inwardX * if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
    val swipe = if (expanded) Modifier else Modifier.pointerInput(menu, inwardX) {
        val threshold = 18.dp.toPx()
        var drag = Offset.Zero
        var opened = false
        detectDragGestures(onDragStart = {
            drag = Offset.Zero
            opened = false
        }) { _, delta ->
            drag += delta
            if (!opened && drag.y * menu.inwardY >= threshold && (menu.centered || drag.x * inwardX >= threshold)) {
                opened = true
                onOpen()
            }
        }
    }
    CornerAction(
        colors, modifier.then(swipe).testTag(menu.tag).semantics {
            stateDescription = if (expanded) "Expanded" else "Collapsed"
            if (expanded) contentDescription = "Close ${menu.title}"
            else if (menu == CornerMenu.Account || (menu == CornerMenu.Spaces && !showSpacePrompt)) {
                contentDescription = menu.title
            }
        },
        label = when {
            expanded -> "Close"
            menu == CornerMenu.Spaces && showSpacePrompt -> "Choose space"
            else -> menu.title
        },
        labelWidth = if (!expanded && menu == CornerMenu.Spaces && showSpacePrompt) spacePromptWidth else cornerLabelWidth(),
        horizontalAlignment = when {
            menu.centered -> Alignment.CenterHorizontally
            menu.atStart -> Alignment.Start
            else -> Alignment.End
        },
        expanded = expanded, hasDropdown = !expanded && menu == CornerMenu.Spaces && showSpacePrompt,
        onClick = onClick,
    ) {
        when {
            expanded -> {
                glyphPath(colors.detail, 6f, 6f, 18f, 18f)
                glyphPath(colors.detail, 18f, 6f, 6f, 18f)
            }
            menu == CornerMenu.Spaces -> spaceGlyph(colors.detail)
            menu == CornerMenu.Account -> {
                drawCircle(colors.detail, radius = 3.2f, center = Offset(12f, 8f), style = glyphStroke)
                drawArc(colors.detail, 200f, 140f, false, Offset(5f, 13f), Size(14f, 12f), style = glyphStroke)
            }
            menu == CornerMenu.Actions -> {
                glyphPath(colors.detail, 5f, 12f, 19f, 12f)
                glyphPath(colors.detail, 12f, 5f, 12f, 19f)
            }
            else -> for (x in listOf(5f, 14f)) for (y in listOf(5f, 14f)) {
                drawRoundRect(colors.detail, Offset(x, y), Size(5f, 5f), CornerRadius(1f), style = glyphStroke)
            }
        }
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
private fun cornerLabelWidth() = with(LocalDensity.current) { maxOf(64.dp, 48.sp.toDp()) }

@Composable
private fun cornerLabelHeight() = with(LocalDensity.current) { maxOf(20.dp, cornerLabelLine.toDp() + 2.dp) }

private fun Modifier.spaceActionSurface(colors: ShellColors, title: String) =
    background(colors.canvas).semantics { paneTitle = title }

private fun Modifier.menuSurface(colors: ShellColors, title: String) = clip(panelShape)
    .background(colors.canvas).border(1.dp, colors.line, panelShape).semantics { paneTitle = title }

@Composable
internal fun ContentHeading(text: String, colors: ShellColors, modifier: Modifier = Modifier, align: TextAlign = TextAlign.Start) {
    BasicText(text, modifier.semantics { heading() }, TextStyle(color = colors.ink, fontSize = 22.sp,
        lineHeight = 28.sp, fontWeight = FontWeight.SemiBold, textAlign = align))
}

@Composable
internal fun BodyText(text: String, colors: ShellColors, modifier: Modifier = Modifier, align: TextAlign = TextAlign.Start) {
    BasicText(text, modifier, TextStyle(color = colors.muted, fontSize = 16.sp, lineHeight = 24.sp, textAlign = align))
}

@Composable
private fun SectionGlyph(section: HibiSection, color: Color, modifier: Modifier) = Glyph(modifier) {
    when (section) {
        HibiSection.SHOPPING -> {
            glyphPath(color, 3f, 9f, 21f, 9f, 19f, 20f, 5f, 20f, closed = true)
            glyphPath(color, 7f, 9f, 10f, 4f)
            glyphPath(color, 17f, 9f, 14f, 4f)
            glyphPath(color, 9f, 13f, 9.5f, 16f)
            glyphPath(color, 15f, 13f, 14.5f, 16f)
        }
        HibiSection.TASKS -> {
            drawRoundRect(color, Offset(4f, 5f), Size(16f, 15f), CornerRadius(2f), style = glyphStroke)
            glyphPath(color, 8f, 5f, 8f, 3f, 16f, 3f, 16f, 5f)
            glyphPath(color, 8f, 12f, 11f, 15f, 16f, 10f)
        }
        HibiSection.NOTES -> {
            glyphPath(color, 5f, 3f, 14f, 3f, 19f, 8f, 19f, 21f, 5f, 21f, closed = true)
            glyphPath(color, 14f, 3f, 14f, 8f, 19f, 8f)
            glyphPath(color, 8f, 12f, 16f, 12f)
            glyphPath(color, 8f, 16f, 14f, 16f)
        }
        HibiSection.ALARMS -> {
            drawCircle(color, radius = 7.5f, center = Offset(12f, 13f), style = glyphStroke)
            glyphPath(color, 12f, 9f, 12f, 13f, 15f, 15f)
            glyphPath(color, 3f, 6f, 7f, 3f)
            glyphPath(color, 17f, 3f, 21f, 6f)
            glyphPath(color, 7f, 19f, 5f, 21f)
            glyphPath(color, 17f, 19f, 19f, 21f)
        }
    }
}

private val panelShape = RoundedCornerShape(24.dp)
private val focusableMenu = PopupProperties(focusable = true, excludeFromSystemGesture = false)
private val shellEdge = 8.dp
private val cornerInset = 4.dp
private val cornerSlotWidth = hibiMinTouchTarget
private val cornerTouchSize = hibiMinTouchTarget
private val cornerCircleSize = 42.dp
private val cornerLabelLine = 16.sp
private val arcRadius = 152.dp
private val wheelClearance = 28.dp
private val overflowActionsTop = cornerInset + cornerTouchSize / 2 + arcRadius + 56.dp
private val spaceCommandsTop = overflowActionsTop + 8.dp
private val spaceCommandHeight = 64.dp
private val wheelLabelWidth = 108.dp
private const val wheelCapacity = 4
