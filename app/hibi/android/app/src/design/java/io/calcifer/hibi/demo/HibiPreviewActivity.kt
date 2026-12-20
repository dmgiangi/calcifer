package io.calcifer.hibi.demo

import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import kotlinx.coroutines.Dispatchers
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Standalone design launcher with an in-memory transport and sample data. */
class HibiPreviewActivity : ComponentActivity() {
    private val endpoints = HibiEndpoints("https://preview.invalid", "https://preview.invalid", "hibi-preview:/callback")
    private val session = HibiAuth(endpoints, PreviewTransport(), SystemClock::elapsedRealtime,
        worker = Dispatchers.IO.limitedParallelism(1))
    private val navigation = object : HibiNavigationStore {
        var destination = HibiDestination(HibiSection.SHOPPING, PREVIEW_HOME)
        override fun read(accountId: String) = destination
        override fun write(accountId: String, destination: HibiDestination) { this.destination = destination }
        override fun clear(accountId: String) = Unit
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        session.startBrowser(::finishPreviewSignIn)
        val shoppingCatalog = hibiShoppingCatalog(this, useNetwork = false)
        setContent {
            CompositionLocalProvider(LocalHibiShoppingCatalog provides shoppingCatalog) {
                HibiScreen(session, shareInvite = {}, navigation = navigation, openBrowser = ::finishPreviewSignIn)
            }
        }
    }

    override fun onDestroy() {
        session.signOut()
        super.onDestroy()
    }

    private fun finishPreviewSignIn(request: Uri) {
        val result = Uri.parse(endpoints.callback).buildUpon().appendQueryParameter("code", "preview")
            .appendQueryParameter("state", request.getQueryParameter("state")).build()
        session.callback(result)
    }
}

private const val PREVIEW_HOME = "10000000-0000-0000-0000-000000000001"
private const val PREVIEW_GARDEN = "10000000-0000-0000-0000-000000000002"
private const val PREVIEW_READ_DELAY_MS = 450L

private class PreviewTransport : HibiTransport {
    private val spaces = linkedMapOf(PREVIEW_HOME to "Demo Home", PREVIEW_GARDEN to "Demo Garden")
    private val carts = mutableMapOf(PREVIEW_HOME to linkedMapOf(
        newId() to cart("Groceries", item("Coffee", "2 bags"), item("Mozzarella")),
        newId() to cart("Household", item("Paper towels")),
    ))

    override fun supportsOfflineAccess() = false
    override fun exchange(code: String, pending: PendingSignIn) = HibiTokens("offline-preview", 3_600_000)
    override fun refresh(credential: String): HibiTokens = error("The preview has no refresh session")

    override fun api(access: String, call: HibiApiRequest): JSONObject {
        val parts = call.path.removePrefix("/api/v1/").split('/')
        // In-memory reads would otherwise complete before the next frame can draw loading feedback.
        if (call.method == "GET" && parts.firstOrNull() == "spaces") Thread.sleep(PREVIEW_READ_DELAY_MS)
        val space = parts.getOrNull(1)
        val action = parts.getOrNull(2)
        return when {
            call.path == "/api/v1/account" -> JSONObject().put("account_id", PREVIEW_HOME)
            parts == listOf("spaces") && call.method == "POST" -> {
                val name = checkNotNull(call.body).getString("name")
                val id = newId()
                spaces[id] = name
                space(id, name)
            }
            parts == listOf("spaces") -> JSONObject().put("spaces", JSONArray(spaces.map { (id, name) -> space(id, name) }))
            space != null && space in spaces && parts.first() == "spaces" -> when (action) {
                null -> space(space, spaces.getValue(space))
                "shopping" -> shopping(space, parts.drop(4), call)
                "invitations" -> if (call.method == "GET") JSONObject().put("invitations", JSONArray()) else unavailable()
                "leave" -> JSONObject().also { spaces.remove(space); carts.remove(space) }
                else -> unavailable()
            }
            call.path == "/api/v1/invitations/accept" -> throw HibiApiFailure(HibiApiError.INVITATION_UNAVAILABLE)
            else -> unavailable()
        }
    }

    private fun shopping(space: String, tail: List<String>, call: HibiApiRequest): JSONObject {
        val list = carts.getOrPut(space) { linkedMapOf() }
        val cartId = tail.firstOrNull()
        val cart = list[cartId]
        val body = call.body
        return when (call.method) {
            "GET" -> JSONObject().put("carts", JSONArray(list.map { (id, value) -> value.put("id", id) }))
            "POST" -> if (cartId == null && body != null) {
                val id = newId()
                cart(body.getString("name")).put("id", id).also { list[id] = it }
            } else if (cart != null && body != null) {
                item(body.getString("name"), body.optString("quantity"), body.optString("note"))
                    .also { cart.getJSONArray("items").put(it) }
            } else unavailable()
            "DELETE" -> {
                val itemId = tail.getOrNull(2)
                if (itemId == null) list.remove(cartId)
                else cart?.getJSONArray("items")?.let { items ->
                    (0 until items.length()).firstOrNull { items.getJSONObject(it).getString("id") == itemId }?.let { items.remove(it) }
                }
                JSONObject()
            }
            else -> unavailable()
        }
    }

    private fun unavailable(): Nothing = throw HibiApiFailure(HibiApiError.OTHER)
    private fun newId() = UUID.randomUUID().toString()
    private fun space(id: String, name: String) = JSONObject().put("id", id).put("name", name)
    private fun cart(name: String, vararg items: JSONObject) = JSONObject().put("name", name).put("items", JSONArray(items.toList()))
    private fun item(name: String, quantity: String = "", note: String = "") = JSONObject()
        .put("id", newId()).put("name", name)
        .put("quantity", quantity.ifBlank { null } ?: JSONObject.NULL)
        .put("note", note.ifBlank { null } ?: JSONObject.NULL)
}
