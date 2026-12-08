package io.calcifer.hibi.demo

import androidx.test.ext.junit.runners.AndroidJUnit4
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
        val replies = ArrayDeque(listOf(
            Reply("GET", ROOT, 200, null, list(cart(OTHER_CART, "Bakery", item(OTHER_ITEM, "Bread")))),
            Reply("POST", ROOT, 201, mapOf("name" to " Market "), cart(CART, "Market")),
            Reply("POST", "$ROOT/$CART/items", 201, mapOf("name" to "Milk", "quantity" to "2", "note" to "Oat"),
                item(ITEM, "Milk").put("quantity", "2").put("note", "Oat")),
            Reply("POST", "$ROOT/$CART/items", 201, mapOf("name" to "Eggs"), item(EXTRA_ITEM, "Eggs")),
            Reply("DELETE", "$ROOT/$CART/items/$ITEM", 204, null, JSONObject()),
            Reply("DELETE", "$ROOT/$CART", 204, null, JSONObject()),
        ))
        val shopping = HibiShopping(SPACE) { call ->
            val (method, path, status, body, response) = replies.removeFirst()
            assertEquals(method, call.method)
            assertEquals(path, call.path)
            assertEquals(status, call.success)
            assertEquals(body, call.body?.let { json -> json.keys().asSequence().associateWith(json::getString) })
            response
        }
        val bakery = HibiShoppingCart(OTHER_CART, "Bakery", listOf(HibiShoppingItem(OTHER_ITEM, "Bread", null, null)))

        shopping.refresh()
        assertEquals(listOf(bakery), shopping.view.carts)
        assertTrue(shopping.createCart(" Market "))
        assertEquals(HibiShoppingCart(CART, "Market", emptyList()), shopping.view.carts?.last())
        assertTrue(shopping.addItem(CART, "Milk", "2", "Oat"))
        assertTrue(shopping.addItem(CART, "Eggs", null, " "))
        assertEquals(listOf(HibiShoppingItem(ITEM, "Milk", "2", "Oat"), HibiShoppingItem(EXTRA_ITEM, "Eggs", null, null)),
            shopping.view.carts?.last()?.items)
        assertTrue(shopping.deleteItem(CART, ITEM))
        assertEquals(listOf(EXTRA_ITEM), shopping.view.carts?.last()?.items?.map { it.id })
        assertTrue(shopping.deleteCart(CART))
        assertEquals(HibiShoppingView(carts = listOf(bakery)), shopping.view)
        assertTrue(replies.isEmpty())
    }

    @Test
    fun missingTargetClearsSnapshotBeforeReloadingVerifiedCarts() = onMain {
        lateinit var shopping: HibiShopping
        var reads = 0
        shopping = HibiShopping(SPACE) { call ->
            if (call.method == "DELETE") throw failure(404, "shopping_not_found")
            if (++reads == 1) list(cart(CART, "Market")) else {
                assertNull(shopping.view.carts)
                assertTrue(shopping.view.busy)
                list(cart(OTHER_CART, "Bakery"))
            }
        }
        shopping.refresh()
        assertFalse(shopping.deleteCart(CART))
        assertEquals(listOf(OTHER_CART), shopping.view.carts?.map { it.id })
        assertEquals("This cart or item is no longer available.", shopping.view.message)
        assertFalse(shopping.view.busy)
        assertEquals(2, reads)
    }

    @Test
    fun deniedMembershipOrSessionDoesNotLeaveAnyCartsVisible() = onMain {
        val denied = listOf(
            failure(404, "space_not_found") to "You no longer have access to this space.",
            failure(404, "shopping_not_found") to "You no longer have access to this space.",
            HibiSessionFailure("Session denied. Sign in again.") to "Session denied. Sign in again.",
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
        assertEquals(before.copy(message = "Check the shopping name, quantity, or note and try again."), shopping.view)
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
    private fun item(id: String, name: String) = JSONObject().put("id", id).put("name", name).put("quantity", JSONObject.NULL)

    private data class Reply(val method: String, val path: String, val status: Int, val body: Map<String, String>?, val response: JSONObject)

    private companion object {
        const val SPACE = "00000000-0000-0000-0000-000000000001"
        const val CART = "00000000-0000-0000-0000-000000000002"
        const val OTHER_CART = "00000000-0000-0000-0000-000000000003"
        const val ITEM = "00000000-0000-0000-0000-000000000004"
        const val OTHER_ITEM = "00000000-0000-0000-0000-000000000005"
        const val EXTRA_ITEM = "00000000-0000-0000-0000-000000000006"
        const val ROOT = "/api/v1/spaces/$SPACE/shopping/carts"
    }
}
