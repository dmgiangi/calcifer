package io.calcifer.hibi.demo

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val shoppingItemInset = 16.dp
private val shoppingQuantityGap = 8.dp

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
    data class CartActions(val cartId: String, val cartName: String) : ShoppingDialog
    data class ItemActions(val cartId: String, val itemId: String, val itemName: String) : ShoppingDialog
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
        ShoppingCartList(listModifier, list, view, openCart, ui, colors, quantityMaxWidth,
            onRefresh, canRefresh, refreshing, membershipFeedback)
        addedTo?.let { cartName ->
            HibiStatus(hibiText("shopping.added", "cart" to cartName), colors,
                Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp)
                    .clip(RoundedCornerShape(8.dp)).background(colors.tint).padding(horizontal = 12.dp, vertical = 8.dp)
                    .testTag("hibi-shopping-added"))
        }
    }

    ui.dialog?.let { destination ->
        key(destination) {
            ShoppingDialogContent(destination, shopping, colors, close = { ui.dialog = null }, next = { ui.dialog = it },
                onItemAdded = { addedTo = it })
        }
    }
}

@Composable
private fun ShoppingCartList(
    modifier: Modifier, list: LazyListState, view: HibiShoppingView, openCart: HibiShoppingCart?, ui: HibiShoppingUi,
    colors: ShellColors, quantityMaxWidth: Dp, onRefresh: () -> Unit, canRefresh: Boolean, refreshing: Boolean,
    membershipFeedback: @Composable () -> Unit,
) {
    val carts = view.carts
    val message = view.message.takeUnless { refreshing }
    val empty = carts?.isEmpty() == true
    LazyColumn(modifier, state = list, contentPadding = PaddingValues(bottom = 12.dp)) {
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
        val cartList = carts.orEmpty()
        cartList.forEachIndexed { index, cart ->
            val expanded = cart.id == openCart?.id
            item("cart:${cart.id}") {
                CartHeader(cart, expanded, colors,
                    onToggle = { ui.openCartId = if (expanded) null else cart.id },
                    onActions = { ui.dialog = ShoppingDialog.CartActions(cart.id, cart.name) },
                )
                if (expanded) HibiDivider(colors, Modifier.padding(start = 44.dp, end = 4.dp, top = 2.dp))
            }
            if (expanded) {
                if (cart.items.isEmpty()) {
                    item("empty:${cart.id}") {
                        BodyText(hibiText("shopping.empty_cart"), colors, Modifier.padding(start = 26.dp, top = 12.dp, bottom = 12.dp))
                    }
                } else {
                    cart.items.forEach { shoppingItem ->
                        item("item:${cart.id}:${shoppingItem.id}") {
                            CartItemRow(shoppingItem, colors, quantityMaxWidth) {
                                ui.dialog = ShoppingDialog.ItemActions(cart.id, shoppingItem.id, shoppingItem.name)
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
private fun CartHeader(
    cart: HibiShoppingCart, expanded: Boolean, colors: ShellColors,
    onToggle: () -> Unit, onActions: () -> Unit,
) {
    val expansionDescription = hibiExpansionDescription(expanded)
    val optionsLabel = hibiText("shopping.cart_options")
    val toggleLabel = hibiText(if (expanded) "shopping.collapse_cart" else "shopping.expand_cart")
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp).clip(RoundedCornerShape(6.dp))
            .then(if (expanded) Modifier.background(colors.tint) else Modifier)
            .testTag("hibi-shopping-cart-${cart.id}")
            .semantics {
                heading()
                stateDescription = expansionDescription
                customActions = listOf(CustomAccessibilityAction(optionsLabel) { onActions(); true })
            }
            .combinedClickable(
                role = Role.Button, onClickLabel = toggleLabel, onClick = onToggle,
                onLongClickLabel = optionsLabel, onLongClick = onActions,
            )
            .heightIn(min = 62.dp).padding(end = 4.dp, top = 8.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(32.dp).background(if (expanded) colors.line.copy(alpha = 0.13f) else colors.tint, CircleShape),
            contentAlignment = Alignment.Center) {
            Glyph(Modifier.size(17.dp)) { shoppingCartGlyph(colors.detail) }
        }
        Column(Modifier.weight(1f)) {
            BasicText(cart.name, style = TextStyle(color = colors.ink, fontSize = 17.sp, lineHeight = 22.sp,
                fontWeight = FontWeight.SemiBold))
            BasicText(hibiText("shopping.item_count", "count" to cart.items.size), style = detailStyle(colors.muted))
        }
        Glyph(Modifier.size(16.dp)) {
            val outer = if (expanded) 15f else 9f
            glyphPath(colors.detail, 5f, outer, 12f, 24f - outer, 19f, outer)
        }
    }
}

@Composable
private fun CartItemRow(item: HibiShoppingItem, colors: ShellColors, quantityMaxWidth: Dp, onActions: () -> Unit) {
    val dotBaselineOffset = with(LocalDensity.current) { 4.sp.toPx().roundToInt() }
    val optionsLabel = hibiText("shopping.item_options")
    Column(
        Modifier.fillMaxWidth().testTag("hibi-shopping-item-${item.id}")
            .combinedClickable(role = Role.Button, onClickLabel = optionsLabel, onClick = onActions,
                onLongClickLabel = optionsLabel, onLongClick = onActions)
            .heightIn(min = hibiMinTouchTarget).padding(start = shoppingItemInset, top = 10.dp, bottom = 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(shoppingQuantityGap),
            verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Spacer(Modifier.alignBy { it.measuredHeight + dotBaselineOffset }.size(4.dp)
                    .background(colors.detail.copy(alpha = 0.5f), CircleShape))
                BasicText(item.name, Modifier.weight(1f).alignByBaseline(),
                    TextStyle(color = colors.ink, fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium))
            }
            item.quantity?.let { quantity ->
                BasicText(quantity, Modifier.widthIn(max = quantityMaxWidth), detailStyle(colors.muted).copy(textAlign = TextAlign.End))
            }
        }
        item.note?.let { note ->
            Row(Modifier.padding(start = 10.dp), horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.width(1.dp).height(13.dp).background(colors.solid))
                BasicText(note, style = detailStyle(colors.detail))
            }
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
    close: () -> Unit, next: (ShoppingDialog) -> Unit, onItemAdded: (String) -> Unit,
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
    val title = hibiText(when (destination) {
        ShoppingDialog.NewCart -> "shopping.new_cart"
        is ShoppingDialog.AddItem -> "shopping.add_item"
        is ShoppingDialog.CartActions -> "shopping.cart_options"
        is ShoppingDialog.ItemActions -> "shopping.item_options"
        is ShoppingDialog.ConfirmCartDelete -> "shopping.confirm_delete_title"
    })
    val context = when (destination) {
        is ShoppingDialog.CartActions -> destination.cartName
        is ShoppingDialog.ItemActions -> destination.itemName
        else -> null
    }
    val draft = remember { ShoppingDraft() }
    var cartId by remember { mutableStateOf((destination as? ShoppingDialog.AddItem)?.initialCartId) }
    val carts = view.carts
    val cart = carts?.firstOrNull { it.id == cartId }
    val confirm = when (destination) {
        ShoppingDialog.NewCart -> HibiDialogAction(hibiText("shopping.create_cart"), "hibi-shopping-submit", enabled) {
            draft.submit { name, _, _ -> submit { shopping.createCart(name) } }
        }
        is ShoppingDialog.AddItem -> HibiDialogAction(hibiText("shopping.add_item"), "hibi-shopping-submit", enabled && cart != null) {
            val currentCart = shopping.view.carts?.firstOrNull { it.id == cartId }
            if (currentCart != null) draft.submit { name, quantity, note ->
                submit(addedCart = currentCart.name) { shopping.addItem(currentCart.id, name, quantity, note) }
            }
        }
        is ShoppingDialog.CartActions -> null
        is ShoppingDialog.ItemActions -> HibiDialogAction(
            hibiText("shopping.delete_item"), "hibi-shopping-delete-item",
            enabled = enabled && carts?.any { it.id == destination.cartId && it.items.any { item -> item.id == destination.itemId } } == true,
            variant = HibiButtonVariant.DangerPrimary,
        ) { submit { shopping.deleteItem(destination.cartId, destination.itemId) } }
        is ShoppingDialog.ConfirmCartDelete -> HibiDialogAction(
            hibiText("shopping.confirm_delete"), "hibi-shopping-confirm-delete",
            enabled = enabled && carts?.any { it.id == destination.cartId } == true,
            variant = HibiButtonVariant.DangerPrimary,
        ) { submit { shopping.deleteCart(destination.cartId) } }
    }
    val addItem = destination is ShoppingDialog.AddItem
    val error = failure ?: view.message.takeIf { addItem }
    HibiDialog(title, colors, onDismiss = { scope.cancel(); close() }, context = context, dismissEnabled = !submitting,
        primaryAction = confirm, refresh = if (addItem) HibiDialogRefresh(enabled, refreshing, ::refresh) else null) {
        if (!refreshing && error != null) {
            ShoppingStatus(hibiText(error), colors, isError = true)
            HibiButton(hibiText("common.retry"), colors, variant = HibiButtonVariant.Quiet, enabled = enabled, onClick = ::refresh)
        }
        when (destination) {
            ShoppingDialog.NewCart -> ShoppingForm(draft, item = false, enabled = enabled, colors = colors)
            is ShoppingDialog.AddItem -> {
                CartDestinationPicker(carts.orEmpty(), cart, enabled, colors) { cartId = it }
                if (carts != null && cartId != null && cart == null) {
                    val messageKey = if (carts.isEmpty()) "shopping.error.cart_missing"
                        else "shopping.error.choose_another_cart"
                    ShoppingStatus(hibiText(messageKey), colors, isError = true)
                }
                when {
                    carts == null && view.busy && !refreshing -> ShoppingStatus(hibiText("shopping.loading_carts"), colors)
                    carts?.isEmpty() == true -> ShoppingStatus(hibiText("shopping.cart_required"), colors)
                }
                ShoppingForm(draft, item = true, enabled = enabled || refreshing, colors = colors)
            }
            is ShoppingDialog.CartActions -> {
                HibiButton(hibiText("shopping.delete_cart"), colors, Modifier.testTag("hibi-shopping-delete-cart"),
                    variant = HibiButtonVariant.Danger, enabled = enabled) {
                    next(ShoppingDialog.ConfirmCartDelete(destination.cartId, destination.cartName))
                }
            }
            is ShoppingDialog.ItemActions -> Unit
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

private class ShoppingDraft {
    var name by mutableStateOf("")
    var quantity by mutableStateOf("")
    var note by mutableStateOf("")
    private var submitted by mutableStateOf(false)
    private val nameError get() = textError(name, name.trim(), 120)
        ?: if (name.isBlank()) HibiMessage("shopping.validation.name_required") else null
    val visibleNameError get() = nameError.takeIf { name.isNotEmpty() || submitted }
    val quantityError get() = textError(quantity, quantity.trim(), 60)
    val noteError get() = textError(note, note.trim(), 280)

    fun submit(action: (String, String?, String?) -> Unit) {
        submitted = true
        if (nameError == null && quantityError == null && noteError == null) {
            action(name.trim(), quantity.trim().ifEmpty { null }, note.trim().ifEmpty { null })
        }
    }
}

@Composable
private fun ShoppingForm(draft: ShoppingDraft, item: Boolean, enabled: Boolean, colors: ShellColors) {
    HibiField(hibiText(if (item) "shopping.item_name" else "shopping.cart_name"),
        if (item) "hibi-shopping-item-name" else "hibi-shopping-cart-name",
        draft.name, { draft.name = it }, colors, enabled = enabled, validation = draft.visibleNameError?.let { hibiText(it) })
    if (item) {
        HibiField(hibiText("shopping.quantity"), "hibi-shopping-item-quantity", draft.quantity, { draft.quantity = it }, colors,
            enabled = enabled, validation = draft.quantityError?.let { hibiText(it) })
        HibiField(hibiText("shopping.note"), "hibi-shopping-item-note", draft.note, { draft.note = it }, colors,
            enabled = enabled, validation = draft.noteError?.let { hibiText(it) }, multiline = true)
    }
}

private fun detailStyle(color: Color) = TextStyle(color = color, fontSize = 14.sp, lineHeight = 18.sp)
private fun textError(value: String, trimmed: String, limit: Int): HibiMessage? = when {
    value.any { Character.isISOControl(it) } -> HibiMessage("shopping.validation.control_characters")
    trimmed.codePointCount(0, trimmed.length) > limit -> HibiMessage("shopping.validation.length", mapOf("limit" to limit))
    else -> null
}
