package io.calcifer.hibi.demo

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject

internal data class HibiShoppingCart(val id: String, val name: String, val items: List<HibiShoppingItem>)
internal data class HibiShoppingItem(
    val id: String, val name: String, val quantity: String?, val note: String?, val catalogProductId: String? = null,
)
internal data class HibiShoppingView(
    val carts: List<HibiShoppingCart>? = null,
    val busy: Boolean = false,
    val message: HibiMessage? = null,
)

internal data class ShoppingCatalogContext(
    val revision: Long, val locale: String, val productId: String?, val quantitySource: String,
) {
    fun toJson() = JSONObject().put("schemaVersion", 1).put("revision", revision).put("locale", locale)
        .put("productSource", if (productId == null) "manual" else "catalog")
        .put("quantitySource", quantitySource)
        .apply { productId?.let { put("productId", it) } }
}

/** An open add-item dialog owns its snapshot, locale, and final input sources. */
internal class ShoppingItemDraft(private val snapshot: ShoppingCatalogSnapshot?, val locale: String) {
    var query by mutableStateOf("")
    var choice by mutableStateOf<ShoppingChoice?>(null)
        private set
    var quantity by mutableStateOf("")
        private set
    var selectedPreset by mutableStateOf<ShoppingPreset?>(null)
        private set
    var note by mutableStateOf("")

    fun choices() = shoppingChoices(snapshot, locale, query)

    fun select(next: ShoppingChoice) {
        if (next != choice) editQuantity("")
        choice = next
    }

    fun editQuantity(text: String) {
        quantity = text
        selectedPreset = null
    }

    fun selectPreset(preset: ShoppingPreset) {
        require(preset in (choice as? ShoppingChoice.Catalog)?.product?.presets.orEmpty())
        quantity = preset.label(locale)
        selectedPreset = preset
    }

    fun catalogContext(): ShoppingCatalogContext? = snapshot?.let {
        ShoppingCatalogContext(it.revision, locale, (choice as? ShoppingChoice.Catalog)?.product?.id, when {
            quantity.isBlank() -> "none"
            selectedPreset != null -> "preset"
            else -> "manual"
        })
    }
}

/** Main-dispatcher state owned by one space and authenticated session, with no coroutine scope of its own. */
internal class HibiShopping(
    private val spaceId: String,
    private val request: suspend (HibiApiRequest) -> JSONObject,
) {
    private var snapshot by mutableStateOf(HibiShoppingView())
    val view: HibiShoppingView get() = snapshot
    private val inFlight = Mutex()

    suspend fun refresh() {
        operation(HibiMessage("shopping.error.load_carts")) { load() }
    }

    suspend fun createCart(name: String): Boolean = mutate({ HibiApiRequest.createCart(spaceId, name) }) { carts, data ->
        val cart = readCart(data)
        carts.filterNot { it.id == cart.id } + cart
    }

    suspend fun addItem(
        cartId: String, name: String, quantity: String?, note: String?, catalogContext: ShoppingCatalogContext? = null,
    ): Boolean = mutate({ HibiApiRequest.addItem(spaceId, cartId, name, quantity, note, catalogContext) }) { carts, data ->
            val item = readItem(data)
            carts.editCart(cartId) { cart -> cart.copy(items = cart.items.filterNot { it.id == item.id } + item) }
        }

    suspend fun moveCart(cartId: String, afterCartId: String?): Boolean =
        mutate({ HibiApiRequest.moveCart(spaceId, cartId, afterCartId) }) { _, _ -> null }

    suspend fun deleteCart(cartId: String): Boolean = mutate({ HibiApiRequest.deleteCart(spaceId, cartId) }) { carts, _ ->
        carts.filterNot { it.id == cartId }
    }

    suspend fun deleteItem(cartId: String, itemId: String): Boolean =
        mutate({ HibiApiRequest.deleteItem(spaceId, cartId, itemId) }) { carts, _ ->
            carts.editCart(cartId) { cart -> cart.copy(items = cart.items.filterNot { it.id == itemId }) }
        }

    private suspend fun mutate(
        call: () -> HibiApiRequest,
        update: (List<HibiShoppingCart>, JSONObject) -> List<HibiShoppingCart>?,
    ): Boolean = operation(HibiMessage("shopping.error.change_unconfirmed"), mutation = true) {
        val data = send(call())
        // The write was acknowledged. If we can't apply it to a known snapshot, reload without retrying it.
        val updated = snapshot.carts?.let { update(it, data) }
        if (updated != null) snapshot = snapshot.copy(carts = updated)
        else reload(HibiMessage("shopping.error.changed_but_not_loaded"))
    }

    private suspend fun operation(fallback: HibiMessage, mutation: Boolean = false, action: suspend () -> Unit): Boolean {
        val context = currentCoroutineContext()
        context.ensureActive()
        if (!inFlight.tryLock()) return false
        val previous = snapshot
        try {
            snapshot = previous.copy(busy = true, message = null)
            return try {
                action()
                true
            } catch (failure: Exception) {
                context.ensureActive()
                if (failure is HibiApiFailure && failure.error == HibiApiError.SHOPPING_NOT_FOUND && mutation) {
                    // A missing target can also mean lost membership. Hide all carts until a list succeeds.
                    reload(HibiMessage("shopping.error.verify_access"), failure.error.uiMessage)
                } else {
                    showFailure(failure, fallback, reading = !mutation)
                }
                false
            }
        } catch (cancelled: CancellationException) {
            // A dismissed dialog can cancel its read while the same Shopping screen is still open.
            // A cancelled write, unlike a read, may already have changed the server's state.
            snapshot = if (mutation) HibiShoppingView() else previous
            throw cancelled
        } finally {
            snapshot = snapshot.copy(busy = false)
            inFlight.unlock()
        }
    }

    private suspend fun send(call: HibiApiRequest): JSONObject {
        currentCoroutineContext().ensureActive()
        return request(call).also { currentCoroutineContext().ensureActive() }
    }

    private suspend fun load() {
        val carts = send(HibiApiRequest.shoppingCarts(spaceId)).objects("carts", ::readCart)
        currentCoroutineContext().ensureActive()
        snapshot = snapshot.copy(carts = carts)
    }

    private suspend fun reload(fallback: HibiMessage, message: HibiMessage? = null) {
        snapshot = snapshot.copy(carts = null)
        try {
            load()
            snapshot = snapshot.copy(message = message)
        } catch (failure: Exception) {
            showFailure(failure, fallback)
        }
    }

    private suspend fun showFailure(failure: Exception, fallback: HibiMessage, reading: Boolean = false) {
        currentCoroutineContext().ensureActive()
        if (failure is CancellationException) throw failure
        val error = (failure as? HibiApiFailure)?.error
        val message = when {
            // A list has no cart/item target; this 404 concerns access to the whole space.
            error == HibiApiError.SHOPPING_NOT_FOUND -> HibiApiError.SPACE_NOT_FOUND.uiMessage
            error != null -> error.uiMessage
            failure is HibiForbidden -> HibiMessage("shopping.error.access_denied")
            failure is HibiUnauthorized -> HibiMessage("auth.error.denied")
            failure is HibiSessionFailure -> failure.uiMessage
            else -> null
        }
        val transientRead = reading && when (failure) {
            is HibiApiFailure -> error == HibiApiError.OTHER
            is HibiForbidden, is HibiUnauthorized -> false
            // HibiAuth uses this type for both transport failures and session invalidation.
            // Keep data only for its known recoverable failures, not for auth or access denial.
            is HibiSessionFailure -> when (failure.uiMessage.key) {
                fallback.key, HibiNetworkUnavailable.key, HibiAccessExpired.key -> true
                else -> false
            }
            else -> true
        }
        snapshot = snapshot.copy(
            carts = snapshot.carts.takeIf { transientRead || error == HibiApiError.INVALID_SHOPPING_INPUT },
            message = message ?: fallback,
        )
    }
}

private fun JSONObject.text(field: String): String = get(field) as String
private fun JSONObject.optionalText(field: String): String? = if (isNull(field)) null else text(field)
private fun <T> JSONObject.objects(field: String, read: (JSONObject) -> T): List<T> = getJSONArray(field).let { array ->
    List(array.length()) { read(array.getJSONObject(it)) }
}
private fun readCart(data: JSONObject) = HibiShoppingCart(data.text("id"), data.text("name"), data.objects("items", ::readItem))
private fun readItem(data: JSONObject) = HibiShoppingItem(
    data.text("id"), data.text("name"), data.optionalText("quantity"), data.optionalText("note"),
    data.opt("catalogProductId") as? String,
)
private fun List<HibiShoppingCart>.editCart(id: String, update: (HibiShoppingCart) -> HibiShoppingCart): List<HibiShoppingCart>? =
    if (none { it.id == id }) null else map { if (it.id == id) update(it) else it }
