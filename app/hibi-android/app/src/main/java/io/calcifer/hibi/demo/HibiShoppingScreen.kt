package io.calcifer.hibi.demo

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
    membershipFeedback: @Composable () -> Unit,
) {
    val view = shopping.view
    val carts = view.carts
    val openCart = ui.openCart(carts)
    val scope = rememberCoroutineScope()
    val list = remember { LazyListState() }
    var addedTo by remember { mutableStateOf<String?>(null) }
    val refresh: () -> Unit = { scope.launch { shopping.refresh() } }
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

    Box(modifier) {
        ShoppingCartList(Modifier.fillMaxSize(), list, view, openCart, ui, colors, refresh, membershipFeedback)
        addedTo?.let { cartName ->
            HibiStatus("Added to $cartName", colors,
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
    colors: ShellColors, refresh: () -> Unit, membershipFeedback: @Composable () -> Unit,
) {
    val carts = view.carts
    LazyColumn(modifier.testTag("hibi-shopping-list"), state = list, contentPadding = PaddingValues(bottom = 12.dp)) {
        item("heading") { CartListHeading(carts?.size, colors) }
        if (view.busy || view.message != null || carts.isNullOrEmpty()) {
            item("status") {
                Column(Modifier.padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    when {
                        view.busy || (carts == null && view.message == null) -> ShoppingStatus(
                            if (carts == null) "Loading shopping carts…" else "Updating shopping…", colors,
                        )
                        view.message != null -> ShoppingStatus(view.message, colors, isError = true)
                        carts.isNullOrEmpty() -> {
                            BodyText("No carts yet", colors)
                            ShoppingStatus("Open Actions to create a cart for this space.", colors)
                        }
                    }
                }
            }
        }
        carts.orEmpty().forEach { cart ->
            val expanded = cart.id == openCart?.id
            item("cart:${cart.id}") {
                CartHeader(cart, expanded, colors,
                    onToggle = { ui.openCartId = if (expanded) null else cart.id },
                    onActions = { ui.dialog = ShoppingDialog.CartActions(cart.id, cart.name) },
                )
                if (!expanded) HibiDivider(colors)
            }
            if (expanded) {
                if (cart.items.isEmpty()) {
                    item("empty:${cart.id}") {
                        BodyText("This cart is empty.", colors, Modifier.padding(start = 16.dp, top = 12.dp, bottom = 12.dp))
                        HibiDivider(colors)
                    }
                } else {
                    cart.items.forEachIndexed { index, shoppingItem ->
                        item("item:${cart.id}:${shoppingItem.id}") {
                            CartItemRow(shoppingItem, colors) {
                                ui.dialog = ShoppingDialog.ItemActions(cart.id, shoppingItem.id, shoppingItem.name)
                            }
                            HibiDivider(colors, if (index == cart.items.lastIndex) Modifier else Modifier.padding(start = 16.dp))
                        }
                    }
                }
            }
        }
        item("footer") {
            Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!carts.isNullOrEmpty()) {
                    ShoppingStatus("Touch and hold a cart or item for more options.", colors)
                }
                HibiButton(
                    if (carts == null && view.message != null) "Retry" else "Refresh carts", colors,
                    Modifier.testTag("hibi-shopping-refresh"), variant = HibiButtonVariant.Quiet, enabled = !view.busy, onClick = refresh,
                )
                membershipFeedback()
            }
        }
    }
}

@Composable
private fun CartListHeading(count: Int?, colors: ShellColors) {
    HibiAccentRule(colors)
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ContentHeading("Carts", colors, Modifier.weight(1f))
        if (count != null) {
            BasicText(count.toString(), Modifier.semantics { contentDescription = cartCount(count) },
                TextStyle(color = colors.danger, fontFamily = FontFamily.Serif, fontSize = 18.sp, fontWeight = FontWeight.Bold))
        }
    }
    HibiDivider(colors)
}

@Composable
private fun CartHeader(
    cart: HibiShoppingCart, expanded: Boolean, colors: ShellColors,
    onToggle: () -> Unit, onActions: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp).clip(RoundedCornerShape(6.dp))
            .then(if (expanded) Modifier.background(colors.tint) else Modifier)
            .testTag("hibi-shopping-cart-${cart.id}")
            .semantics {
                heading()
                stateDescription = if (expanded) "Expanded" else "Collapsed"
                customActions = listOf(CustomAccessibilityAction("Cart options") { onActions(); true })
            }
            .combinedClickable(
                role = Role.Button, onClickLabel = if (expanded) "Collapse cart" else "Expand cart", onClick = onToggle,
                onLongClickLabel = "Cart options", onLongClick = onActions,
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
            BasicText(itemCount(cart.items.size), style = detailStyle(colors.muted))
        }
        Glyph(Modifier.size(16.dp)) {
            val outer = if (expanded) 15f else 9f
            glyphPath(colors.detail, 5f, outer, 12f, 24f - outer, 19f, outer)
        }
    }
}

@Composable
private fun CartItemRow(item: HibiShoppingItem, colors: ShellColors, onActions: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(start = 16.dp).testTag("hibi-shopping-item-${item.id}")
            .combinedClickable(role = Role.Button, onClickLabel = "Item options", onClick = onActions,
                onLongClickLabel = "Item options", onLongClick = onActions)
            .heightIn(min = hibiMinTouchTarget).padding(vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            BasicText(item.name, Modifier.weight(1f),
                TextStyle(color = colors.ink, fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium))
            item.quantity?.let { quantity ->
                BasicText(quantity, Modifier.widthIn(max = 128.dp), detailStyle(colors.muted).copy(textAlign = TextAlign.End))
            }
        }
        item.note?.let { note ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.width(1.dp).height(13.dp).background(colors.danger))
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
    var pending by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    val enabled = !view.busy && !pending
    fun submit(addedCart: String? = null, action: suspend () -> Boolean) {
        if (pending || shopping.view.busy) return
        pending = true
        failure = null
        scope.launch {
            try {
                if (action()) {
                    addedCart?.let(onItemAdded)
                    close()
                } else {
                    failure = shopping.view.message ?: "Could not confirm the change. Refresh before trying again."
                }
            } finally {
                pending = false
            }
        }
    }
    fun refresh() {
        if (pending || shopping.view.busy) return
        pending = true
        scope.launch {
            try {
                shopping.refresh()
                failure = shopping.view.message
            } finally {
                pending = false
            }
        }
    }
    val title = when (destination) {
        ShoppingDialog.NewCart -> "New cart"
        is ShoppingDialog.AddItem -> "Add item"
        is ShoppingDialog.CartActions -> "Cart options"
        is ShoppingDialog.ItemActions -> "Item options"
        is ShoppingDialog.ConfirmCartDelete -> "Delete cart?"
    }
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
        ShoppingDialog.NewCart -> HibiDialogAction("Create cart", "hibi-shopping-submit", enabled) {
            draft.submit { name, _, _ -> submit { shopping.createCart(name) } }
        }
        is ShoppingDialog.AddItem -> HibiDialogAction("Add item", "hibi-shopping-submit", enabled && cart != null) {
            if (cart != null) draft.submit { name, quantity, note ->
                submit(addedCart = cart.name) { shopping.addItem(cart.id, name, quantity, note) }
            }
        }
        is ShoppingDialog.CartActions -> null
        is ShoppingDialog.ItemActions -> HibiDialogAction(
            "Delete item", "hibi-shopping-delete-item",
            enabled = enabled && carts?.any { it.id == destination.cartId && it.items.any { item -> item.id == destination.itemId } } == true,
            variant = HibiButtonVariant.DangerPrimary,
        ) { submit { shopping.deleteItem(destination.cartId, destination.itemId) } }
        is ShoppingDialog.ConfirmCartDelete -> HibiDialogAction(
            "Delete cart and items", "hibi-shopping-confirm-delete",
            enabled = enabled && carts?.any { it.id == destination.cartId } == true,
            variant = HibiButtonVariant.DangerPrimary,
        ) { submit { shopping.deleteCart(destination.cartId) } }
    }
    HibiDialog(title, colors, close, context = context, dismissEnabled = !pending, primaryAction = confirm) {
        when (destination) {
            ShoppingDialog.NewCart -> ShoppingForm(draft, item = false, enabled = enabled, colors = colors)
            is ShoppingDialog.AddItem -> {
                CartDestinationPicker(carts.orEmpty(), cart, enabled, colors) { cartId = it }
                if (carts.isNullOrEmpty()) {
                    ShoppingStatus(if (view.busy) "Loading shopping carts…" else if (carts == null)
                        "Refresh carts before adding an item." else "Create a cart from Actions before adding an item.", colors)
                } else if (cartId != null && cart == null) {
                    ShoppingStatus("This cart is no longer available. Choose another cart.", colors, isError = true)
                }
                ShoppingForm(draft, item = true, enabled = enabled, colors = colors)
            }
            is ShoppingDialog.CartActions -> {
                HibiButton("Delete cart", colors, Modifier.testTag("hibi-shopping-delete-cart"),
                    variant = HibiButtonVariant.Danger, enabled = enabled) {
                    next(ShoppingDialog.ConfirmCartDelete(destination.cartId, destination.cartName))
                }
            }
            is ShoppingDialog.ItemActions -> Unit
            is ShoppingDialog.ConfirmCartDelete -> {
                BodyText("Delete “${destination.cartName}” and all its items for everyone in this space? This can’t be undone.", colors)
            }
        }
        failure?.let { ShoppingStatus(it, colors, isError = true) }
        if (failure != null || (destination is ShoppingDialog.AddItem && view.carts == null && !view.busy)) {
            HibiButton("Refresh carts", colors, variant = HibiButtonVariant.Quiet, enabled = enabled, onClick = ::refresh)
        }
        if (pending) ShoppingStatus("Updating shopping…", colors)
    }
}

@Composable
private fun CartDestinationPicker(
    carts: List<HibiShoppingCart>, cart: HibiShoppingCart?, enabled: Boolean, colors: ShellColors, select: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val showList = expanded && carts.isNotEmpty()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HibiButton(if (cart == null) "Choose a cart" else "Cart: ${cart.name}", colors,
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
    private val nameError get() = textError(name, name.trim(), 120) ?: if (name.isBlank()) "Enter a name." else null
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
    HibiField(if (item) "Item name" else "Cart name", if (item) "hibi-shopping-item-name" else "hibi-shopping-cart-name",
        draft.name, { draft.name = it }, colors, enabled = enabled, validation = draft.visibleNameError)
    if (item) {
        HibiField("Quantity (optional)", "hibi-shopping-item-quantity", draft.quantity, { draft.quantity = it }, colors,
            enabled = enabled, validation = draft.quantityError)
        HibiField("Note (optional)", "hibi-shopping-item-note", draft.note, { draft.note = it }, colors,
            enabled = enabled, validation = draft.noteError, multiline = true)
    }
}

private fun detailStyle(color: Color) = TextStyle(color = color, fontSize = 14.sp, lineHeight = 18.sp)
private fun itemCount(count: Int) = if (count == 1) "1 item" else "$count items"
private fun cartCount(count: Int) = if (count == 1) "1 cart" else "$count carts"
private fun textError(value: String, trimmed: String, limit: Int): String? = when {
    value.any { Character.isISOControl(it) } -> "Remove line breaks and other control characters."
    trimmed.codePointCount(0, trimmed.length) > limit -> "Use $limit characters or fewer."
    else -> null
}
