package io.calcifer.hibi.demo

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.launch

internal enum class HibiSection(val key: String, val labelKey: String, val preview: Preview? = null) {
    SHOPPING("shopping", "sections.shopping.label"),
    TASKS("tasks", "sections.tasks.label", Preview("sections.tasks.title", "sections.tasks.body")),
    NOTES("notes", "sections.notes.label", Preview("sections.notes.title", "sections.notes.body")),
    ALARMS("alarms", "sections.alarms.label", Preview("sections.alarms.title", "sections.alarms.body"));

    data class Preview(val titleKey: String, val bodyKey: String)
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
    onLanguage: () -> Unit,
    onSignOut: () -> Unit,
    onDeleteAccount: (() -> Unit)?,
) {
    val activeSpaceLabel = view.activeSpace?.let(view::label)
    val hasActiveSpace = activeSpaceLabel != null
    val colors = hibiColors()
    val shoppingUi = if (shopping != null) remember(shopping) { HibiShoppingUi() } else null
    val shoppingList = if (shopping != null) remember(shopping) { LazyListState() } else null
    val sectionScroll = rememberScrollState()
    val pull = remember { HibiPullState() }
    val shoppingView = shopping?.view
    val defaultCart = shoppingView?.carts?.firstOrNull()
    val corners = CornerMenu.entries.filter {
        when (it) {
            CornerMenu.Sections -> hasActiveSpace
            CornerMenu.Actions -> shoppingUi != null
            else -> true
        }
    }
    var openMenu by remember { mutableStateOf<CornerMenu?>(null) }
    val menu = openMenu?.takeIf { it in corners }
    val scope = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }
    val progressMessage = when {
        refreshBlocked || shoppingUi?.dialog != null -> null
        refreshing -> HibiMessage("common.refreshing")
        view.memberships == null && (view.membershipBusy || view.membershipMessage == null) ->
            HibiMessage("spaces.loading")
        hasActiveSpace && section == HibiSection.SHOPPING && shoppingView?.carts == null && shoppingView?.message == null ->
            HibiMessage("common.loading")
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
    val items = when (menu) {
        CornerMenu.Spaces -> view.memberships.orEmpty().map { space ->
            HibiWheelItem("hibi-space-${space.id}", hibiSpaceLabel(view.label(space)), view.activeId == space.id, Role.RadioButton,
                icon = DrawScope::spaceGlyph,
            ) { onSpace(space.id) }
        }
        CornerMenu.Account -> listOfNotNull(
            HibiWheelItem("hibi-open-theme", hibiText("appearance.theme"), icon = DrawScope::themeGlyph, action = onTheme),
            HibiWheelItem("hibi-open-language", hibiText("appearance.language"), icon = DrawScope::languageGlyph,
                action = onLanguage),
            HibiWheelItem("hibi-sign-out", hibiText("auth.sign_out"), icon = DrawScope::signOutGlyph,
                destructive = true, action = onSignOut),
            onDeleteAccount?.let { action ->
                HibiWheelItem("hibi-delete-account", hibiText("account_deletion.action"),
                    icon = DrawScope::deleteAccountGlyph, destructive = true, action = action)
            },
        )
        CornerMenu.Sections -> HibiSection.entries.map { destination ->
            HibiWheelItem("hibi-section-${destination.key}", hibiText(destination.labelKey), destination == section, Role.Tab,
                icon = { sectionGlyph(destination, it) },
            ) { onSection(destination) }
        }
        CornerMenu.Actions -> listOf(
            HibiWheelItem("hibi-shopping-new-cart", hibiText("shopping.new_cart"), icon = { shoppingCartGlyph(it, add = true) }) {
                shoppingUi?.newCart()
            },
            HibiWheelItem("hibi-shopping-add-item", hibiText("shopping.add_item"), icon = DrawScope::addItemGlyph,
                detail = defaultCart?.let { hibiText("shopping.add_item_cart_detail", "cart" to it.name) },
                contentDescription = defaultCart?.let { hibiText("shopping.add_item_in_cart", "cart" to it.name) },
            ) { shoppingUi?.addItem(defaultCart) },
        )
        null -> emptyList()
    }
    val spaceCommands = if (menu == CornerMenu.Spaces) {
        val command: @Composable (HibiSpaceAction) -> HibiWheelItem? = { action ->
            if (action.scoped && !hasActiveSpace) null else HibiWheelItem(
                action.tag, hibiText(action.labelKey), destructive = action == HibiSpaceAction.Leave,
                enabled = action.scoped || !view.membershipBusy,
            ) { onSpaceAction(action) }
        }
        HibiWheelCommands(hibiText("spaces.actions"), listOf(
            command(HibiSpaceAction.Create), command(HibiSpaceAction.Join),
            command(HibiSpaceAction.Invite), command(HibiSpaceAction.Invitations),
            HibiWheelItem("hibi-space-refresh", hibiText("spaces.refresh"), enabled = canRefresh, action = refreshSpaces),
            command(HibiSpaceAction.Leave),
        ))
    } else null
    BoxWithConstraints(
        Modifier.fillMaxSize().background(colors.canvas).windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = shellEdge),
    ) {
        val availableWidth = maxWidth
        val cornerClearance = hibiWheelClearance()
        // Keep closed controls above the pull target, and under the popup when Actions is open.
        val cornerZIndex = if (menu == null) 1f else 0f
        corners.filter { menu == null || menu == CornerMenu.Actions || it == menu }.forEach { corner ->
            val expanded = corner == menu
            key(corner) {
                HibiWheel(
                    corner.anchor(), colors, expanded, if (expanded) items else emptyList(),
                    anchorModifier = Modifier.zIndex(cornerZIndex),
                    commands = spaceCommands.takeIf { expanded },
                    collapsedPrompt = if (corner == CornerMenu.Spaces && !hasActiveSpace) hibiText("spaces.choose_prompt") else null,
                    scrimAlpha = if (corner == CornerMenu.Actions) 0.72f else 0.86f,
                ) { openMenu = if (it) corner else null }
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
                SectionHeader(hibiSpaceLabel(activeSpaceLabel), section, colors, refreshShopping.takeIf { shoppingRefreshEnabled })
            } else {
                Spacer(Modifier.height(cornerClearance))
            }
            val gutter = if (availableWidth < 480.dp) 4.dp else 16.dp
            val page = Modifier.weight(1f).padding(horizontal = gutter).widthIn(max = 600.dp).fillMaxWidth()
            Column(page) {
                HibiProgressReveal(pull, progressMessage, colors, topGap = if (hasActiveSpace) 8.dp else 0.dp)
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
    }
}

@Composable
private fun SectionHeader(space: String, section: HibiSection, colors: ShellColors, refreshShopping: (() -> Unit)?) {
    val refreshLabel = if (refreshShopping != null) hibiText("shopping.refresh") else null
    Box(
        Modifier.fillMaxWidth().padding(top = hibiWheelInset).padding(horizontal = hibiWheelLabelWidth())
            .heightIn(min = hibiMinTouchTarget),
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
                hibiText(section.labelKey), Modifier.testTag("hibi-current-section").semantics {
                    heading()
                    if (refreshShopping != null && refreshLabel != null) {
                        customActions = listOf(CustomAccessibilityAction(refreshLabel) { refreshShopping(); true })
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
        section.preview?.let { SectionPreview(section, it, colors) }
    } else {
        Column(Modifier.fillMaxWidth().padding(top = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when {
                memberships == null -> if (message != null && !view.membershipBusy) {
                    ContentHeading(hibiText("spaces.load_failed_title"), colors)
                    BodyText(hibiText(message), colors, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    HibiButton(hibiText("common.retry"), colors, variant = HibiButtonVariant.Quiet, onClick = onRefresh)
                }
                memberships.isEmpty() -> {
                    ContentHeading(hibiText("spaces.empty_title"), colors)
                    BodyText(hibiText("spaces.empty_body"), colors)
                    Spacer(Modifier.height(4.dp))
                    HibiButton(hibiText("spaces.create_first"), colors, variant = HibiButtonVariant.Primary,
                        enabled = !view.membershipBusy) { onSpaceAction(HibiSpaceAction.Create) }
                    HibiButton(hibiText("invitations.have_code"), colors, enabled = !view.membershipBusy) {
                        onSpaceAction(HibiSpaceAction.Join)
                    }
                }
                else -> {
                    ContentHeading(hibiText("spaces.choose_title"), colors)
                    BodyText(hibiText("spaces.choose_body"), colors)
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
            BodyText(hibiText("spaces.updating_memberships"), colors, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        } else if (view.membershipMessage != null) {
            BodyText(hibiText(view.membershipMessage), colors, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            HibiButton(hibiText("common.retry"), colors, variant = HibiButtonVariant.Quiet, onClick = onRefresh)
        }
    }
}

@Composable
private fun SectionPreview(section: HibiSection, preview: HibiSection.Preview, colors: ShellColors) {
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
            Glyph(Modifier.size(36.dp).offset(x = (-2).dp)) { sectionGlyph(section, colors.detail) }
        }
        ContentHeading(hibiText(preview.titleKey), colors, align = TextAlign.Center)
        BodyText(hibiText(preview.bodyKey), colors, Modifier.widthIn(max = 310.dp), align = TextAlign.Center)
        BasicText(
            hibiText("sections.unavailable"),
            Modifier.background(colors.tint, CircleShape).padding(horizontal = 12.dp, vertical = 6.dp),
            TextStyle(color = colors.detail, fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
        )
    }
}

private enum class CornerMenu(
    val labelKey: String, val closeLabelKey: String, val tag: String, val placement: HibiWheelPlacement,
    val describeIcon: Boolean = false, val icon: HibiWheelIcon,
) {
    Spaces("shell.spaces", "shell.close_spaces", "hibi-space-picker", HibiWheelPlacement.TopStart,
        describeIcon = true, icon = DrawScope::spaceGlyph),
    Account("shell.account", "shell.close_account", "hibi-account", HibiWheelPlacement.TopEnd,
        describeIcon = true, icon = { color ->
            drawCircle(color, radius = 3.2f, center = Offset(12f, 8f), style = glyphStroke)
            drawArc(color, 200f, 140f, false, Offset(5f, 13f), Size(14f, 12f), style = glyphStroke)
        }),
    Sections("shell.sections", "shell.close_sections", "hibi-sections-toggle", HibiWheelPlacement.BottomCenter,
        icon = { color ->
            for (x in listOf(5f, 14f)) for (y in listOf(5f, 14f)) {
                drawRoundRect(color, Offset(x, y), Size(5f, 5f), CornerRadius(1f), style = glyphStroke)
            }
        }),
    Actions("shell.actions", "shell.close_actions", "hibi-shopping-actions-toggle", HibiWheelPlacement.BottomEnd,
        icon = { color ->
            glyphPath(color, 5f, 12f, 19f, 12f)
            glyphPath(color, 12f, 5f, 12f, 19f)
        });

    @Composable
    fun anchor(): HibiWheelAnchor {
        val label = hibiText(labelKey)
        return HibiWheelAnchor(label, tag, placement, contentDescription = label.takeIf { describeIcon },
            closeDescription = hibiText(closeLabelKey), icon = icon)
    }
}

@Composable
internal fun ContentHeading(text: String, colors: ShellColors, modifier: Modifier = Modifier, align: TextAlign = TextAlign.Start) {
    BasicText(text, modifier.semantics { heading() }, TextStyle(color = colors.ink, fontSize = 22.sp,
        lineHeight = 28.sp, fontWeight = FontWeight.SemiBold, textAlign = align))
}

@Composable
internal fun BodyText(text: String, colors: ShellColors, modifier: Modifier = Modifier, align: TextAlign = TextAlign.Start) {
    BasicText(text, modifier, TextStyle(color = colors.muted, fontSize = 16.sp, lineHeight = 24.sp, textAlign = align))
}

private fun DrawScope.spaceGlyph(color: Color) {
    drawRoundRect(color, Offset(4f, 7f), Size(12f, 12f), CornerRadius(3f), style = glyphStroke)
    glyphPath(color, 9f, 4f, 16f, 4f, 20f, 8f, 20f, 15f)
}

private fun DrawScope.themeGlyph(color: Color) {
    drawRoundRect(color, Offset(4f, 5f), Size(16f, 14f), CornerRadius(3f), style = glyphStroke)
    for (x in listOf(8f, 12f, 16f)) drawCircle(color, radius = 1f, center = Offset(x, 12f))
}

private fun DrawScope.signOutGlyph(color: Color) {
    glyphPath(color, 11f, 4f, 5f, 4f, 5f, 20f, 11f, 20f)
    glyphPath(color, 10f, 12f, 21f, 12f)
    glyphPath(color, 17f, 8f, 21f, 12f, 17f, 16f)
}

private fun DrawScope.addItemGlyph(color: Color) {
    glyphPath(color, 3f, 6f, 14f, 6f)
    glyphPath(color, 3f, 12f, 11f, 12f)
    glyphPath(color, 3f, 18f, 8f, 18f)
    glyphPath(color, 13f, 14f, 21f, 14f)
    glyphPath(color, 17f, 10f, 17f, 18f)
}

private fun DrawScope.sectionGlyph(section: HibiSection, color: Color) {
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

private val shellEdge = 8.dp
