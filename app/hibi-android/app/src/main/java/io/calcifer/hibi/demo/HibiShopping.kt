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
internal data class HibiShoppingItem(val id: String, val name: String, val quantity: String?, val note: String?)
internal data class HibiShoppingView(
    val carts: List<HibiShoppingCart>? = null,
    val busy: Boolean = false,
    val message: String? = null,
)

/** Main-dispatcher state owned by one space and authenticated session, with no coroutine scope of its own. */
internal class HibiShopping(
    private val spaceId: String,
    private val request: suspend (HibiApiRequest) -> JSONObject,
) {
    private var snapshot by mutableStateOf(HibiShoppingView())
    val view: HibiShoppingView get() = snapshot
    private val inFlight = Mutex()

    suspend fun refresh() {
        operation("Could not load shopping carts. Try again.") { load() }
    }

    suspend fun createCart(name: String): Boolean = mutate({ HibiApiRequest.createCart(spaceId, name) }) { carts, data ->
        val cart = readCart(data)
        carts.filterNot { it.id == cart.id } + cart
    }

    suspend fun addItem(cartId: String, name: String, quantity: String?, note: String?): Boolean =
        mutate({ HibiApiRequest.addItem(spaceId, cartId, name, quantity, note) }) { carts, data ->
            val item = readItem(data)
            carts.editCart(cartId) { cart -> cart.copy(items = cart.items.filterNot { it.id == item.id } + item) }
        }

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
    ): Boolean = operation("Could not confirm the shopping change. Refresh before trying again.", mutation = true) {
        val data = send(call())
        // The write was acknowledged. If we can't apply it to a known snapshot, reload without retrying it.
        val updated = snapshot.carts?.let { update(it, data) }
        if (updated != null) snapshot = snapshot.copy(carts = updated)
        else reload("Shopping changed, but the carts could not be loaded. Refresh to see the change.")
    }

    private suspend fun operation(fallback: String, mutation: Boolean = false, action: suspend () -> Unit): Boolean {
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
                    reload("Could not verify access to shopping carts. Refresh to try again.", failure.error.message)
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

    private suspend fun reload(fallback: String, message: String? = null) {
        snapshot = snapshot.copy(carts = null)
        try {
            load()
            snapshot = snapshot.copy(message = message)
        } catch (failure: Exception) {
            showFailure(failure, fallback)
        }
    }

    private suspend fun showFailure(failure: Exception, fallback: String, reading: Boolean = false) {
        currentCoroutineContext().ensureActive()
        if (failure is CancellationException) throw failure
        val error = (failure as? HibiApiFailure)?.error
        val message = when {
            // A list has no cart/item target; this 404 concerns access to the whole space.
            error == HibiApiError.SHOPPING_NOT_FOUND -> HibiApiError.SPACE_NOT_FOUND.message
            error != null -> error.message
            failure is HibiForbidden -> "Access denied."
            failure is HibiUnauthorized -> "Session denied. Sign in again."
            failure is HibiSessionFailure -> failure.message
            else -> null
        }
        val transientRead = reading && when (failure) {
            is HibiApiFailure -> error == HibiApiError.OTHER
            is HibiForbidden, is HibiUnauthorized -> false
            // HibiAuth uses this type for both transport failures and session invalidation.
            // Keep data only for its known recoverable messages, not for auth or access denial.
            is HibiSessionFailure -> when (failure.message) {
                fallback, "Network unavailable. Try again.", "Session access expired. Try again." -> true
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
private fun readItem(data: JSONObject) = HibiShoppingItem(data.text("id"), data.text("name"), data.optionalText("quantity"), data.optionalText("note"))
private fun List<HibiShoppingCart>.editCart(id: String, update: (HibiShoppingCart) -> HibiShoppingCart): List<HibiShoppingCart>? =
    if (none { it.id == id }) null else map { if (it.id == id) update(it) else it }
