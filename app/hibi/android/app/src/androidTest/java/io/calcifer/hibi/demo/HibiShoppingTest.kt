package io.calcifer.hibi.demo

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

@RunWith(AndroidJUnit4::class)
class HibiShoppingTest {
    @Test
    fun requestsUseTheShoppingContractAndApplyOnlyServerData() = onMain {
        val contract = ShoppingContract()
        val replies = ArrayDeque(listOf(
            "emptyCarts", "blankCartName", "newCart", "itemWithText", "itemWithOmittedText",
            "populatedCarts", "itemDeleted", "cartDeleted",
        ))
        val space = contract.parameter("emptyCarts", "space")
        val cartId = contract.parameter("itemWithText", "cart")
        val itemId = contract.parameter("itemDeleted", "item")
        val shopping = HibiShopping(space) { call -> contract.reply(replies.removeFirst(), call) }
        val cart = HibiShoppingCart(cartId, "Market", emptyList())
        val apples = HibiShoppingItem(itemId, "Apples", "2 kg", "Green")
        val eggs = HibiShoppingItem(contract.responseId("itemWithOmittedText"), "Eggs", null, null)

        shopping.refresh()
        assertEquals(emptyList<HibiShoppingCart>(), shopping.view.carts)
        assertFalse(shopping.createCart(" "))
        assertEquals(HibiMessage("shopping.error.invalid_input"), shopping.view.message)
        assertTrue(shopping.createCart(" Market　"))
        assertEquals(listOf(cart), shopping.view.carts)
        assertTrue(shopping.addItem(cartId, " Apples ", " 2 kg　", " Green "))
        assertTrue(shopping.addItem(cartId, "Eggs", null, " "))
        val populated = listOf(cart.copy(items = listOf(apples, eggs)))
        assertEquals(populated, shopping.view.carts) // Decode both create responses.
        shopping.refresh()
        assertEquals(populated, shopping.view.carts) // Decode the nested list response.
        assertTrue(shopping.deleteItem(cartId, itemId))
        assertEquals(listOf(cart.copy(items = listOf(eggs))), shopping.view.carts)
        assertTrue(shopping.deleteCart(cartId))
        assertEquals(HibiShoppingView(carts = emptyList()), shopping.view)
        assertTrue(replies.isEmpty())
    }

    @Test
    fun missingTargetClearsSnapshotBeforeReloadingVerifiedCarts() = onMain {
        lateinit var shopping: HibiShopping
        var reads = 0
        shopping = HibiShopping(SPACE) { call ->
            if (call.method == "DELETE") throw failure(404, "shopping_not_found")
            if (++reads == 1) list(cart(CART, "Market", JSONObject().put("id", LEGACY_ITEM).put("name", "Bread"))) else {
                assertNull(shopping.view.carts)
                assertTrue(shopping.view.busy)
                list(cart(OTHER_CART, "Bakery"))
            }
        }
        shopping.refresh()
        // The router emits nulls, but the decoder also tolerates absent old optional keys.
        assertEquals(listOf(HibiShoppingItem(LEGACY_ITEM, "Bread", null, null)), shopping.view.carts?.single()?.items)
        assertFalse(shopping.deleteCart(CART))
        assertEquals(listOf(OTHER_CART), shopping.view.carts?.map { it.id })
        assertEquals(HibiMessage("shopping.error.target_missing"), shopping.view.message)
        assertFalse(shopping.view.busy)
        assertEquals(2, reads)
    }

    @Test
    fun deniedMembershipOrSessionDoesNotLeaveAnyCartsVisible() = onMain {
        val denied = listOf(
            failure(404, "space_not_found") to HibiMessage("spaces.error.no_access"),
            failure(404, "shopping_not_found") to HibiMessage("spaces.error.no_access"),
            HibiSessionFailure(HibiMessage("auth.error.denied")) to HibiMessage("auth.error.denied"),
        )
        for ((error, message) in denied) {
            var reads = 0
            val shopping = HibiShopping(SPACE) { call ->
                if (call.method == "GET" && ++reads == 1) list(cart(CART, "Market")) else throw error
            }
            shopping.refresh()
            assertNotNull(shopping.view.carts)
            assertFalse(shopping.deleteCart(CART))
            assertEquals(HibiShoppingView(message = message), shopping.view)
            assertEquals(if (error is HibiApiFailure && error.error == HibiApiError.SHOPPING_NOT_FOUND) 2 else 1, reads)
        }
    }

    @Test
    fun validationFailurePreservesTheLastVerifiedSnapshot() = onMain {
        val shopping = HibiShopping(SPACE) { call ->
            if (call.method == "GET") list(cart(CART, "Market")) else throw failure(400, "invalid_shopping_input")
        }
        shopping.refresh()
        val before = shopping.view
        assertFalse(shopping.createCart(" "))
        assertEquals(before.copy(message = HibiMessage("shopping.error.invalid_input")), shopping.view)
    }

    @Test
    fun acknowledgedCreationIsNotRepeatedWhenReconciliationFails() = onMain {
        val methods = mutableListOf<String>()
        val shopping = HibiShopping(SPACE) { call ->
            methods += call.method
            if (call.method == "POST") cart(CART, "Market") else error("Unavailable")
        }
        assertTrue(shopping.createCart("Market"))
        assertEquals(listOf("POST", "GET"), methods)
        assertNull(shopping.view.carts)
        assertNotNull(shopping.view.message)
        assertFalse(shopping.view.busy)
    }

    @Test
    fun overlapIsRefusedAndCancellationDiscardsEvenANonCooperativeResponse() = onMain {
        val waiting = CompletableDeferred<Continuation<JSONObject>>()
        var calls = 0
        val shopping = HibiShopping(SPACE) {
            when (++calls) {
                1, 3 -> list(cart(CART, "Market"))
                2 -> suspendCoroutine { waiting.complete(it) }
                else -> error("Unexpected request")
            }
        }
        shopping.refresh()
        val creating = launch { shopping.createCart("Late") }
        val response = waiting.await()
        try {
            assertEquals(listOf(CART), shopping.view.carts?.map { it.id })
            assertTrue(shopping.view.busy)
            assertFalse(shopping.deleteCart(CART))
            shopping.refresh()
            assertEquals(2, calls)
        } finally {
            creating.cancel()
            response.resume(cart(OTHER_CART, "Late"))
        }
        creating.join()
        assertTrue(creating.isCancelled)
        assertEquals(HibiShoppingView(), shopping.view)
        shopping.refresh()
        assertEquals(listOf(CART), shopping.view.carts?.map { it.id })
    }

    private fun onMain(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        withTimeout(5_000) { withContext(Dispatchers.Main.immediate, block) }
    }

    private fun failure(status: Int, code: String) = HibiApiFailure(hibiApiError(status, code))
    private fun list(vararg carts: JSONObject) = JSONObject().put("carts", JSONArray(carts.toList()))
    private fun cart(id: String, name: String, vararg items: JSONObject) =
        JSONObject().put("id", id).put("name", name).put("items", JSONArray(items.toList()))

    private class ShoppingContract {
        // Packaging this instrumentation APK first validates these exact examples against OpenAPI.
        private val paths = asset("openapi.yaml").getJSONObject("paths")
        private val examples = asset("shopping-examples.json")

        fun parameter(name: String, key: String): String =
            examples.getJSONObject(name).getJSONObject("pathParameters").getString(key)

        fun responseId(name: String): String = examples.getJSONObject(name).getJSONObject("response").getString("id")

        fun reply(name: String, call: HibiApiRequest): JSONObject {
            val example = examples.getJSONObject(name)
            val (method, template, operation) = paths.keys().asSequence().flatMap { path ->
                val entry = paths.getJSONObject(path)
                entry.keys().asSequence().mapNotNull { verb ->
                    entry.optJSONObject(verb)?.takeIf { it.optString("operationId") == example.getString("operationId") }
                        ?.let { Triple(verb, path, it) }
                }
            }.single()
            val path = example.getJSONObject("pathParameters").keys().asSequence().fold(template) { current, key ->
                current.replace("{$key}", parameter(name, key))
            }
            val success = operation.getJSONObject("responses").keys().asSequence().map(String::toInt).single { it in 200..299 }
            assertEquals("$name method", method.uppercase(), call.method)
            assertEquals("$name path", path, call.path)
            assertEquals("$name expected success status", success, call.success)
            assertEquals("$name request JSON", structuralJson(example.opt("request")), structuralJson(call.body))

            val status = example.getInt("status")
            val response = example.optJSONObject("response")
            if (status != success) throw HibiApiFailure(hibiApiError(status, checkNotNull(response).getString("error")))
            // The real transport converts a wire-level 204 to an empty object before Shopping sees it.
            return response ?: JSONObject()
        }

        private fun asset(name: String): JSONObject = InstrumentationRegistry.getInstrumentation().context.assets
            .open("hibi-contracts/$name").bufferedReader().use { JSONObject(it.readText()) }

        private fun structuralJson(value: Any?): Any? = when {
            value === JSONObject.NULL -> null
            value is JSONObject -> value.keys().asSequence().associateWith { structuralJson(value.get(it)) }
            value is JSONArray -> List(value.length()) { structuralJson(value.get(it)) }
            else -> value
        }
    }

    private companion object {
        const val SPACE = "00000000-0000-0000-0000-000000000001"
        const val CART = "00000000-0000-0000-0000-000000000002"
        const val OTHER_CART = "00000000-0000-0000-0000-000000000003"
        const val LEGACY_ITEM = "00000000-0000-0000-0000-000000000005"
    }
}
