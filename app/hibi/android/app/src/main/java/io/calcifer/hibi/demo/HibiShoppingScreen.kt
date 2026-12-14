package io.calcifer.hibi.demo

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.roundToInt
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val shoppingCartHeaderInset = 6.dp
private val shoppingCartIconSize = 32.dp
private val shoppingCartHeaderGap = 12.dp
private val shoppingItemInset = 16.dp
private val shoppingQuantityGap = 8.dp
private val shoppingSwipeThreshold = 48.dp
private val shoppingSwipeMaxReveal = 52.dp

// Remembered inside the current section, authenticated session, and verified space.
internal class HibiShoppingUi {
    var openCartId by mutableStateOf<String?>(null)
    var dialog by mutableStateOf<ShoppingDialog?>(null)

    fun openCart(carts: List<HibiShoppingCart>?) = carts?.firstOrNull { it.id == openCartId }
    fun newCart() { dialog = ShoppingDialog.NewCart }
    fun addItem(cart: HibiShoppingCart?) { dialog = ShoppingDialog.AddItem(cart?.id) }
}

internal sealed interface ShoppingDialog {
    data object NewCart : ShoppingDialog
    data class AddItem(val initialCartId: String?) : ShoppingDialog
    data class ConfirmCartDelete(val cartId: String, val cartName: String) : ShoppingDialog
}

@Composable
internal fun HibiShoppingScreen(
    shopping: HibiShopping,
    ui: HibiShoppingUi,
    colors: ShellColors,
    modifier: Modifier,
    list: LazyListState,
    onRefresh: () -> Unit,
    canRefresh: Boolean,
    refreshing: Boolean,
    membershipFeedback: @Composable () -> Unit,
) {
    val view = shopping.view
    val carts = view.carts
    val openCart = ui.openCart(carts)
    var addedTo by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(shopping) { shopping.refresh() }
    val catalog = LocalHibiShoppingCatalog.current
    val locale = shoppingLocale()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val catalogScope = rememberCoroutineScope()
    DisposableEffect(lifecycle, catalog) {
        // Adding the observer also dispatches ON_RESUME if Shopping is opened while foregrounded.
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && catalog != null) {
                catalogScope.launch { catalog.revalidate() }
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(addedTo) {
        if (addedTo != null) {
            delay(5_000)
            addedTo = null
        }
    }
    LaunchedEffect(carts, ui.openCartId) {
        if (carts != null && openCart == null) ui.openCartId = null
    }

    BoxWithConstraints(modifier.testTag("hibi-shopping-list")) {
        val listModifier = Modifier.fillMaxSize().testTag("hibi-content-refresh")
        val itemWidth = (maxWidth - shoppingItemInset - shoppingQuantityGap).coerceAtLeast(0.dp)
        val quantityMaxWidth = minOf(128.dp, itemWidth * 0.4f)
        val mutationScope = rememberCoroutineScope()
        ShoppingCartList(listModifier, list, view, openCart, ui, colors, quantityMaxWidth,
            onRefresh, canRefresh, refreshing, catalog?.snapshot, locale,
            onMove = { cart, after -> mutationScope.launch { shopping.moveCart(cart, after) } },
            onDeleteItem = { cart, item -> mutationScope.launch { shopping.deleteItem(cart, item) } },
            membershipFeedback = membershipFeedback)
        addedTo?.let { cartName ->
            HibiStatus(hibiText("shopping.added", "cart" to cartName), colors,
                Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp)
                    .clip(RoundedCornerShape(8.dp)).background(colors.tint).padding(horizontal = 12.dp, vertical = 8.dp)
                    .testTag("hibi-shopping-added"))
        }
    }

    ui.dialog?.let { destination ->
        key(destination) {
            ShoppingDialogContent(destination, shopping, colors, close = { ui.dialog = null }, onItemAdded = { addedTo = it })
        }
    }
}

@Composable
private fun ShoppingCartList(
    modifier: Modifier, list: LazyListState, view: HibiShoppingView, openCart: HibiShoppingCart?, ui: HibiShoppingUi,
    colors: ShellColors, quantityMaxWidth: Dp, onRefresh: () -> Unit, canRefresh: Boolean, refreshing: Boolean,
    catalog: ShoppingCatalogSnapshot?, locale: String, onMove: (String, String?) -> Unit,
    onDeleteItem: (String, String) -> Unit, membershipFeedback: @Composable () -> Unit,
) {
    val carts = view.carts
    val cartList = carts.orEmpty()
    val cartIds = remember(cartList) { cartList.map(HibiShoppingCart::id) }
    val message = view.message.takeUnless { refreshing }
    val empty = carts?.isEmpty() == true
    val mayMutate = !view.busy && !refreshing && ui.dialog == null
    val mayReorder = mayMutate && cartList.size > 1
    val reorder = remember(list) { HibiCartReorder() }
    val target = reorder.target(list, cartIds)
    LazyColumn(modifier.reorderCartHeaders(list, reorder, cartIds, mayReorder, onMove),
        state = list, contentPadding = PaddingValues(bottom = 12.dp)) {
        item("heading") { CartListHeading(colors) }
        item("membership-feedback") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { membershipFeedback() }
        }
        if (message != null || empty) {
            item("status") {
                Column(Modifier.padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    when {
                        message != null -> {
                            ShoppingStatus(hibiText(message), colors, isError = true)
                            HibiButton(hibiText("common.retry"), colors, Modifier.testTag("hibi-shopping-refresh"),
                                variant = HibiButtonVariant.Quiet, enabled = canRefresh, onClick = onRefresh)
                        }
                        empty -> {
                            BodyText(hibiText("shopping.no_carts"), colors)
                            ShoppingStatus(hibiText("shopping.open_actions"), colors)
                        }
                    }
                }
            }
        }
        cartList.forEachIndexed { index, cart ->
            val expanded = cart.id == openCart?.id
            item(cartHeaderKey(cart.id)) {
                val moveActions = if (!mayReorder) emptyList() else buildList {
                    if (index > 0) add(CustomAccessibilityAction(hibiText("shopping.move_cart_up")) {
                        onMove(cart.id, cartList.getOrNull(index - 2)?.id); true
                    })
                    if (index < cartList.lastIndex) add(CustomAccessibilityAction(hibiText("shopping.move_cart_down")) {
                        onMove(cart.id, cartList[index + 1].id); true
                    })
                }
                Box(Modifier.fillMaxWidth()) {
                    CartHeader(cart, expanded, colors, moveActions,
                        dragging = reorder.draggedId == cart.id,
                        onToggle = { ui.openCartId = if (expanded) null else cart.id },
                        onSwipeRight = { ui.dialog = ShoppingDialog.ConfirmCartDelete(cart.id, cart.name) },
                    )
                    if (target?.cartId == cart.id) {
                        Spacer(Modifier.align(if (target.after) Alignment.BottomCenter else Alignment.TopCenter)
                            .fillMaxWidth().height(2.dp).background(colors.detail).testTag("hibi-shopping-drop-target"))
                    }
                }
                if (expanded) {
                    HibiDivider(colors, Modifier.padding(
                        start = shoppingCartHeaderInset + shoppingCartIconSize + shoppingCartHeaderGap,
                        end = 4.dp, top = 2.dp,
                    ).testTag("hibi-shopping-cart-rule-${cart.id}"))
                }
            }
            if (expanded) {
                if (cart.items.isEmpty()) {
                    item("empty:${cart.id}") {
                        BodyText(hibiText("shopping.empty_cart"), colors, Modifier.padding(start = 26.dp, top = 12.dp, bottom = 12.dp))
                    }
                } else {
                    cart.items.forEach { shoppingItem ->
                        item("item:${cart.id}:${shoppingItem.id}") {
                            val product = catalog?.product(locale, shoppingItem.catalogProductId)
                            CartItemRow(shoppingItem, product, colors, quantityMaxWidth, canDelete = mayMutate) {
                                onDeleteItem(cart.id, shoppingItem.id)
                            }
                        }
                    }
                }
                if (index < cartList.lastIndex) item("gap:${cart.id}") { Spacer(Modifier.height(10.dp)) }
            }
        }
    }
}

@Composable
private fun CartListHeading(colors: ShellColors) {
    Box(Modifier.fillMaxWidth().padding(top = 3.dp, bottom = 4.dp), contentAlignment = Alignment.Center) {
        ContentHeading(hibiText("shopping.carts"), colors, align = TextAlign.Center)
    }
}

@Composable
private fun Modifier.onRightSwipe(
    onSwipeRight: () -> Unit, onDistanceChanged: (Dp) -> Unit,
): Modifier {
    val action by rememberUpdatedState(onSwipeRight)
    val reportDistance by rememberUpdatedState(onDistanceChanged)
    return pointerInput(Unit) {
        var drag = 0f
        // Keep the net distance uncapped so reversing below the threshold disarms deletion.
        // Horizontal touch slop leaves vertical scroll and pull-to-refresh to the list.
        detectHorizontalDragGestures(
            onDragStart = { drag = 0f },
            onDragEnd = {
                reportDistance(0.dp)
                if (drag >= shoppingSwipeThreshold.toPx()) action()
            },
            onDragCancel = { reportDistance(0.dp) },
            onHorizontalDrag = { _, amount ->
                drag += amount
                reportDistance(drag.coerceAtLeast(0f).toDp())
            },
        )
    }
}

@Composable
private fun CartHeader(
    cart: HibiShoppingCart, expanded: Boolean, colors: ShellColors, moveActions: List<CustomAccessibilityAction>,
    dragging: Boolean, onToggle: () -> Unit, onSwipeRight: () -> Unit,
) {
    val expansionDescription = hibiExpansionDescription(expanded)
    val toggleLabel = hibiText(if (expanded) "shopping.collapse_cart" else "shopping.expand_cart")
    Box(Modifier.padding(vertical = 2.dp)) {
        ShoppingSwipeRow(
            colors, canSwipe = !dragging, onSwipeRight = onSwipeRight,
            releaseHintKey = "shopping.swipe_release_to_confirm_cart", trashTag = "hibi-shopping-cart-swipe-trash",
            idleColor = if (expanded || dragging) colors.tint else Color.Transparent,
            modifier = Modifier.testTag("hibi-shopping-cart-${cart.id}")
                .semantics {
                    heading()
                    stateDescription = expansionDescription
                    if (moveActions.isNotEmpty()) customActions = moveActions
                }
                .clickable(role = Role.Button, onClickLabel = toggleLabel, onClick = onToggle),
        ) { surface, hint, hintColor ->
            Row(
                surface.heightIn(min = 62.dp).padding(start = shoppingCartHeaderInset, end = 4.dp, top = 8.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(shoppingCartHeaderGap), verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(shoppingCartIconSize).testTag("hibi-shopping-cart-icon-${cart.id}")
                    .background(if (expanded) colors.line.copy(alpha = 0.13f) else colors.tint, CircleShape),
                    contentAlignment = Alignment.Center) {
                    Glyph(Modifier.size(17.dp)) { shoppingCartGlyph(colors.detail) }
                }
                Column(Modifier.weight(1f)) {
                    BasicText(cart.name, style = TextStyle(color = colors.ink, fontSize = 17.sp, lineHeight = 22.sp,
                        fontWeight = FontWeight.SemiBold))
                    BasicText(hibiText("shopping.item_count", "count" to cart.items.size), style = detailStyle(colors.muted))
                    if (hint != null) BasicText(hint, style = detailStyle(hintColor).copy(fontWeight = FontWeight.SemiBold))
                }
                Glyph(Modifier.size(16.dp)) {
                    val outer = if (expanded) 15f else 9f
                    glyphPath(colors.detail, 5f, outer, 12f, 24f - outer, 19f, outer)
                }
            }
        }
    }
}

@Composable
private fun CartItemRow(
    item: HibiShoppingItem, product: ShoppingCatalogProduct?, colors: ShellColors, quantityMaxWidth: Dp,
    canDelete: Boolean, onSwipeRight: () -> Unit,
) {
    ShoppingSwipeRow(
        colors, canSwipe = canDelete, onSwipeRight = onSwipeRight,
        releaseHintKey = "shopping.swipe_release_to_delete", trashTag = "hibi-shopping-item-swipe-trash",
        modifier = Modifier.testTag("hibi-shopping-item-${item.id}").semantics(mergeDescendants = true) {},
    ) { surface, hint, hintColor ->
        CartItemContent(item, product, colors, quantityMaxWidth, hint, hintColor, surface)
    }
}

@Composable
private fun ShoppingSwipeRow(
    colors: ShellColors, canSwipe: Boolean, onSwipeRight: () -> Unit, releaseHintKey: String, trashTag: String,
    modifier: Modifier, idleColor: Color = Color.Transparent,
    content: @Composable (Modifier, String?, Color) -> Unit,
) {
    var distance by remember(canSwipe) { mutableStateOf(0.dp) }
    val dragging = distance > 0.dp
    val armed = distance >= shoppingSwipeThreshold
    val reveal by animateDpAsState(
        distance.coerceAtMost(shoppingSwipeMaxReveal),
        animationSpec = if (dragging) snap() else tween(durationMillis = 150),
        label = "shoppingSwipeReveal",
    )
    val swipe = if (canSwipe) Modifier.onRightSwipe(onSwipeRight) { distance = it } else Modifier
    val hint = when {
        armed -> hibiText(releaseHintKey)
        dragging -> hibiText("shopping.swipe_keep_dragging")
        else -> null
    }
    val rowColor = if (reveal > 0.dp) {
        lerp(colors.canvas, colors.danger, if (armed) 0.15f else 0.08f)
    } else idleColor
    val shape = RoundedCornerShape(6.dp)
    Box(
        Modifier.fillMaxWidth().clip(shape).then(modifier).then(swipe)
            .background(if (reveal == 0.dp) Color.Transparent else if (armed) colors.danger else colors.tint),
    ) {
        if (reveal >= 20.dp) {
            Box(Modifier.align(AbsoluteAlignment.CenterLeft).width(reveal), contentAlignment = Alignment.Center) {
                Glyph(Modifier.size(20.dp).then(
                    if (armed) Modifier.testTag(trashTag) else Modifier,
                )) {
                    if (armed) {
                        val color = colors.onDanger
                        glyphPath(color, 4f, 7f, 20f, 7f)
                        glyphPath(color, 9f, 7f, 9f, 4f, 15f, 4f, 15f, 7f)
                        glyphPath(color, 6.5f, 7f, 7.5f, 20f, 16.5f, 20f, 17.5f, 7f)
                        glyphPath(color, 10f, 10.5f, 10f, 16.5f)
                        glyphPath(color, 14f, 10.5f, 14f, 16.5f)
                    } else glyphPath(colors.detail, 5f, 12f, 19f, 12f, 13f, 6f, 19f, 12f, 13f, 18f)
                }
            }
        }
        content(Modifier.fillMaxWidth().absolutePadding(left = reveal).background(rowColor, shape),
            hint, if (armed) colors.danger else colors.muted)
    }
}

@Composable
private fun CartItemContent(
    item: HibiShoppingItem, product: ShoppingCatalogProduct?, colors: ShellColors, quantityMaxWidth: Dp,
    swipeHint: String?, hintColor: Color, modifier: Modifier,
) {
    val markerBaselineOffset = with(LocalDensity.current) { 5.sp.toPx().roundToInt() }
    Row(
        modifier.heightIn(min = hibiMinTouchTarget).padding(start = shoppingItemInset, top = 10.dp, bottom = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(shoppingQuantityGap),
    ) {
        Box(
            Modifier.alignBy { it.measuredHeight / 2 + markerBaselineOffset }.size(28.dp)
                .testTag("hibi-shopping-item-marker-${item.id}"),
            contentAlignment = Alignment.Center,
        ) {
            val icon = product?.icon
            if (icon == null) Spacer(Modifier.size(4.dp).background(colors.muted, CircleShape))
            else ShoppingProductIcon(icon, colors.muted, Modifier.fillMaxSize().testTag("hibi-shopping-item-icon-${item.id}"))
        }
        Column(Modifier.weight(1f).alignBy(FirstBaseline), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(product?.name ?: item.name,
                style = TextStyle(color = colors.ink, fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium))
            if (product != null && product.name != item.name) {
                BasicText(hibiText("shopping.original_name", "name" to item.name), style = detailStyle(colors.muted))
            }
            item.note?.let { note ->
                BasicText(note, Modifier.drawBehind {
                    val inset = 4.dp.toPx()
                    val x = if (layoutDirection == LayoutDirection.Ltr) -inset else size.width + inset
                    drawLine(colors.solid, Offset(x, 2.dp.toPx()), Offset(x, size.height - 2.dp.toPx()), 1.dp.toPx())
                }, style = detailStyle(colors.muted))
            }
            if (swipeHint != null) BasicText(swipeHint, style = detailStyle(hintColor).copy(fontWeight = FontWeight.SemiBold))
        }
        item.quantity?.let { quantity ->
            BasicText(quantity, Modifier.widthIn(max = quantityMaxWidth).alignByBaseline(),
                detailStyle(colors.muted).copy(textAlign = TextAlign.End))
        }
    }
}

@Composable
private fun ShoppingStatus(text: String, colors: ShellColors, isError: Boolean = false) {
    BasicText(text, Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        detailStyle(if (isError) colors.danger else colors.muted))
}

@Composable
private fun ShoppingDialogContent(
    destination: ShoppingDialog, shopping: HibiShopping, colors: ShellColors,
    close: () -> Unit, onItemAdded: (String) -> Unit,
) {
    val view = shopping.view
    val scope = rememberCoroutineScope()
    var submitting by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<HibiMessage?>(null) }
    val enabled = !view.busy && !submitting && !refreshing
    fun submit(addedCart: String? = null, action: suspend () -> Boolean) {
        if (submitting || refreshing || shopping.view.busy) return
        submitting = true
        failure = null
        scope.launch {
            try {
                if (action()) {
                    addedCart?.let(onItemAdded)
                    close()
                } else {
                    failure = shopping.view.message ?: HibiMessage("common.error.change_unconfirmed")
                }
            } finally {
                submitting = false
            }
        }
    }
    fun refresh() {
        if (submitting || refreshing || shopping.view.busy) return
        refreshing = true
        scope.launch {
            try {
                shopping.refresh()
                failure = shopping.view.message
            } finally {
                refreshing = false
            }
        }
    }
    val catalogSnapshot = LocalHibiShoppingCatalog.current?.snapshot
    val locale = shoppingLocale()
    val itemDraft = if (destination is ShoppingDialog.AddItem) remember { ShoppingItemDraft(catalogSnapshot, locale) } else null
    var confirmingItem by remember { mutableStateOf(false) }
    val choice = itemDraft?.choice
    val title = hibiText(when (destination) {
        ShoppingDialog.NewCart -> "shopping.new_cart"
        is ShoppingDialog.AddItem -> if (confirmingItem) "shopping.quantity_title" else "shopping.add_item"
        is ShoppingDialog.ConfirmCartDelete -> "shopping.confirm_delete_title"
    })
    val cartDraft = remember { ShoppingCartDraft() }
    var cartId by remember { mutableStateOf((destination as? ShoppingDialog.AddItem)?.initialCartId) }
    val carts = view.carts
    // If Add item opened before the first read, preselect once when carts arrive.
    LaunchedEffect(carts) {
        if (destination is ShoppingDialog.AddItem && cartId == null) cartId = carts?.firstOrNull()?.id
    }
    val cart = carts?.firstOrNull { it.id == cartId }
    val context = (destination as? ShoppingDialog.AddItem)?.let {
        cart?.takeIf { confirmingItem }?.let { hibiText("shopping.add_item_cart_detail", "cart" to it.name) }
    }
    val confirm = when (destination) {
        ShoppingDialog.NewCart -> HibiDialogAction(hibiText("shopping.create_cart"), "hibi-shopping-submit", enabled) {
            cartDraft.submit { name -> submit { shopping.createCart(name) } }
        }
        is ShoppingDialog.AddItem -> if (confirmingItem && itemDraft != null && choice != null) {
            val quantity = itemDraft.quantity.trim().ifEmpty { null }
            val note = itemDraft.note.trim().ifEmpty { null }
            HibiDialogAction(hibiText("shopping.add_to_cart"), "hibi-shopping-submit", enabled && cart != null &&
                textError(itemDraft.quantity, 60) == null && textError(itemDraft.note, 280) == null) {
                val currentCart = shopping.view.carts?.firstOrNull { it.id == cartId }
                if (currentCart != null) {
                    val provenance = itemDraft.catalogContext()
                    submit(addedCart = currentCart.name) { shopping.addItem(currentCart.id, choice.name.trim(), quantity, note, provenance) }
                }
            }
        } else null
        is ShoppingDialog.ConfirmCartDelete -> HibiDialogAction(
            hibiText("shopping.confirm_delete"), "hibi-shopping-confirm-delete",
            enabled = enabled && carts?.any { it.id == destination.cartId } == true,
            variant = HibiButtonVariant.DangerPrimary,
        ) { submit { shopping.deleteCart(destination.cartId) } }
    }
    val addItem = destination is ShoppingDialog.AddItem
    val error = failure ?: view.message.takeIf { addItem }
    HibiDialog(title, colors, onDismiss = {
        if (confirmingItem) confirmingItem = false else { scope.cancel(); close() }
    }, context = context,
        dismissLabel = hibiText(if (confirmingItem) "shopping.back" else "common.cancel"), dismissEnabled = !submitting,
        primaryAction = confirm,
        refresh = if (addItem) HibiDialogRefresh(enabled, refreshing, showButton = false, onRefresh = ::refresh) else null,
        scrollKey = confirmingItem) {
        if (!refreshing && error != null) {
            ShoppingStatus(hibiText(error), colors, isError = true)
            HibiButton(hibiText("common.retry"), colors, variant = HibiButtonVariant.Quiet, enabled = enabled, onClick = ::refresh)
        }
        when (destination) {
            ShoppingDialog.NewCart -> HibiField(hibiText("shopping.cart_name"), "hibi-shopping-cart-name",
                cartDraft.name, { cartDraft.name = it }, colors, enabled = enabled,
                validation = cartDraft.visibleNameError?.let { hibiText(it) })
            is ShoppingDialog.AddItem -> {
                if (!confirmingItem || cart == null) CartDestinationPicker(carts.orEmpty(), cart, enabled, colors) { cartId = it }
                if (carts != null && cartId != null && cart == null) {
                    val messageKey = if (carts.isEmpty()) "shopping.error.cart_missing"
                        else "shopping.error.choose_another_cart"
                    ShoppingStatus(hibiText(messageKey), colors, isError = true)
                }
                when {
                    carts == null && view.busy && !refreshing -> ShoppingStatus(hibiText("shopping.loading_carts"), colors)
                    carts?.isEmpty() == true -> ShoppingStatus(hibiText("shopping.cart_required"), colors)
                }
                if (itemDraft != null) {
                    if (confirmingItem && choice != null) {
                        ShoppingQuantityStep(itemDraft, choice, enabled || refreshing, colors)
                    } else {
                        ShoppingNameStep(itemDraft, enabled || refreshing, colors) {
                            itemDraft.select(it)
                            confirmingItem = true
                        }
                    }
                }
            }
            is ShoppingDialog.ConfirmCartDelete -> {
                BodyText(hibiText("shopping.confirm_delete_body", "cart" to destination.cartName), colors)
            }
        }
        if (submitting || (refreshing && !addItem)) ShoppingStatus(hibiText("shopping.updating"), colors)
    }
}

@Composable
private fun CartDestinationPicker(
    carts: List<HibiShoppingCart>, cart: HibiShoppingCart?, enabled: Boolean, colors: ShellColors, select: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val showList = expanded && carts.isNotEmpty()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HibiButton(if (cart == null) hibiText("shopping.choose_cart") else hibiText("shopping.selected_cart", "cart" to cart.name), colors,
            Modifier.fillMaxWidth().testTag("hibi-shopping-cart-destination"),
            enabled = enabled && carts.isNotEmpty(), expanded = showList) { expanded = !expanded }
        if (showList) {
            carts.forEach { choice ->
                HibiButton(choice.name, colors, Modifier.fillMaxWidth().testTag("hibi-shopping-choose-${choice.id}"),
                    enabled = enabled, selected = choice.id == cart?.id) {
                    select(choice.id)
                    expanded = false
                }
            }
        }
    }
}

private class ShoppingCartDraft {
    var name by mutableStateOf("")
    private var submitted by mutableStateOf(false)
    private val nameError get() = textError(name, 120)
        ?: if (name.isBlank()) HibiMessage("shopping.validation.name_required") else null
    val visibleNameError get() = nameError.takeIf { name.isNotEmpty() || submitted }

    fun submit(action: (String) -> Unit) {
        submitted = true
        if (nameError == null) action(name.trim())
    }
}

@Composable
private fun ShoppingNameStep(draft: ShoppingItemDraft, enabled: Boolean, colors: ShellColors, select: (ShoppingChoice) -> Unit) {
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val validation = textError(draft.query, 120)
    HibiField(hibiText("shopping.item_name"), "hibi-shopping-item-name", draft.query, { draft.query = it }, colors,
        enabled = enabled, validation = validation?.let { hibiText(it) })
    val choices = remember(draft, draft.query) { if (validation == null) draft.choices() else emptyList() }
    if (choices.isEmpty()) return
    val columns = 3
    val rows = minOf(2, (choices.size + columns - 1) / columns)
    val gap = 8.dp
    val iconSize = 52.dp
    val iconGap = 4.dp
    val inset = 8.dp
    val foreground = hibiTonalDialogForeground(colors, enabled)
    val labelStyle = hibiControlText(foreground).copy(textAlign = TextAlign.Center)
    val labelAutoSize = remember(labelStyle.fontSize) {
        TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = labelStyle.fontSize)
    }
    val labelHeight = rememberTextMeasurer().measure("A", labelStyle).size.height
    val tileHeight = with(LocalDensity.current) {
        (iconSize.roundToPx() + iconGap.roundToPx() + 2 * inset.roundToPx() + labelHeight).toDp()
    }
    val gridHeight = with(LocalDensity.current) { (rows * tileHeight.roundToPx() + (rows - 1) * gap.roundToPx()).toDp() }
    // Reset the viewport when the query changes so the highest-ranked results are visible again.
    key(draft.query) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns),
            modifier = Modifier.fillMaxWidth().height(gridHeight).testTag("hibi-shopping-suggestions"),
            verticalArrangement = Arrangement.spacedBy(gap), horizontalArrangement = Arrangement.spacedBy(gap),
        ) {
            items(choices, key = { choice ->
                when (choice) {
                    is ShoppingChoice.Catalog -> "product-${choice.product.id}"
                    is ShoppingChoice.Manual -> "manual"
                }
            }) { choice ->
                val product = (choice as? ShoppingChoice.Catalog)?.product
                val label = if (product == null) hibiText("shopping.use_typed_name", "name" to choice.name) else choice.name
                val tag = if (product == null) "hibi-shopping-use-manual" else "hibi-shopping-suggestion-${product.id}"
                Column(
                    Modifier.height(tileHeight).testTag(tag)
                        .hibiButtonSurface(colors, variant = HibiButtonVariant.Tonal, enabled = enabled, onClick = {
                            focus.clearFocus()
                            keyboard?.hide()
                            select(choice)
                        }).padding(inset),
                    verticalArrangement = Arrangement.spacedBy(iconGap), horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    val icon = if (product == null) shoppingManualIcon else product.icon
                    val iconModifier = Modifier.size(iconSize)
                    if (icon == null) Spacer(iconModifier)
                    else ShoppingProductIcon(icon, foreground, iconModifier.testTag("$tag-icon"))
                    BasicText(label, style = labelStyle, softWrap = false, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, autoSize = labelAutoSize)
                }
            }
        }
    }
}

@Composable
private fun ShoppingQuantityStep(draft: ShoppingItemDraft, choice: ShoppingChoice, enabled: Boolean, colors: ShellColors) {
    val product = (choice as? ShoppingChoice.Catalog)?.product
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        product?.icon?.let { ShoppingProductIcon(it, colors.detail, Modifier.size(24.dp)) }
        BasicText(choice.name, style = hibiControlText(colors.ink).copy(fontSize = 17.sp, lineHeight = 22.sp))
    }
    val presets = product?.presets.orEmpty().take(6)
    if (presets.isNotEmpty()) {
        Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BasicText(hibiText("shopping.quick_quantities"), Modifier.semantics { heading() }, hibiControlText(colors.ink))
            presets.chunked(3).forEachIndexed { rowIndex, row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEachIndexed { columnIndex, preset ->
                        HibiButton(preset.label(draft.locale), colors,
                            Modifier.weight(1f).testTag("hibi-shopping-preset-${rowIndex * 3 + columnIndex}"),
                            enabled = enabled, selected = draft.selectedPreset == preset) { draft.selectPreset(preset) }
                    }
                    repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
    HibiField(hibiText("shopping.quantity"), "hibi-shopping-item-quantity", draft.quantity, draft::editQuantity, colors,
        enabled = enabled, validation = textError(draft.quantity, 60)?.let { hibiText(it) })
    HibiField(hibiText("shopping.note"), "hibi-shopping-item-note", draft.note, { draft.note = it }, colors,
        enabled = enabled, validation = textError(draft.note, 280)?.let { hibiText(it) }, multiline = true)
}

@Composable
private fun shoppingLocale(): String = LocalHibiCatalog.current?.invoke()?.locale ?: selectHibiLocale(LocalContext.current)

private fun detailStyle(color: Color) = TextStyle(color = color, fontSize = 14.sp, lineHeight = 18.sp)
private fun textError(value: String, limit: Int): HibiMessage? = when {
    value.any { Character.isISOControl(it) } -> HibiMessage("shopping.validation.control_characters")
    value.trim().let { it.codePointCount(0, it.length) } > limit -> HibiMessage("shopping.validation.length", mapOf("limit" to limit))
    else -> null
}
