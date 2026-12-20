package io.calcifer.hibi.demo

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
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
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

@RunWith(AndroidJUnit4::class)
class HibiShoppingTest {
    @Test
    fun catalogRefreshKeepsACompleteSnapshotAndReusesVerifiedObjects() = onMain(timeoutMillis = 30_000) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val source = ShoppingPublicationFixture()
        val context = instrumentation.targetContext
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "shopping-catalog-").toFile()
        fun updates() = HibiShoppingCatalogUpdates(directory, { context.assets.open("hibi-shopping-catalog.zip") }, source)
        val catalog = updates()
        try {
            catalog.revalidate()
            val initial = checkNotNull(catalog.snapshot)
            assertNotNull(initial.product("it", "wholegrain-bread"))
            val seedEtag = context.assets.open("hibi-shopping-catalog.zip").use { input ->
                java.util.zip.ZipInputStream(input).use { zip ->
                    assertEquals("manifest.json", zip.nextEntry.name)
                    "\"sha256-${shoppingDigest(zip.readBytes())}\""
                }
            }
            assertEquals(seedEtag, source.lastEtag)
            assertTrue(source.requests.isEmpty())

            val revision = initial.revision + 1
            source.publish(revision)
            catalog.revalidate()
            assertEquals(revision, catalog.snapshot?.revision)
            assertEquals("Wholegrain bread", catalog.snapshot?.product("en", "wholegrain-bread")?.name)

            source.requests.clear()
            val next = revision + 1
            val changedName = "Whole grain bread"
            val english = """{"bread":{"name":"Bread"},"wholegrain-bread":{"name":"$changedName"}}"""
            val changed = source.publish(next, english)
            source.reply = { throw IOException("interrupted download") }
            catalog.revalidate()
            assertEquals(revision, catalog.snapshot?.revision)
            source.reply = { "bad digest".toByteArray() }
            catalog.revalidate()
            assertEquals(revision, catalog.snapshot?.revision)
            source.reply = null
            val invalid = source.publish(next, "{}")
            catalog.revalidate()
            assertEquals(revision, catalog.snapshot?.revision)
            assertEquals(listOf(changed, changed, invalid), source.requests)

            source.requests.clear()
            source.publish(next, english)
            catalog.revalidate()
            assertEquals(next, catalog.snapshot?.revision)
            assertEquals(changedName, catalog.snapshot?.product("en", "wholegrain-bread")?.name)
            assertEquals(listOf(changed), source.requests)

            source.requests.clear()
            source.publish(revision)
            catalog.revalidate()
            assertEquals(next, catalog.snapshot?.revision)
            assertTrue(source.requests.isEmpty())
            source.manifest = null // Transport maps a bodyless 304 to no download.
            val restarted = updates()
            restarted.revalidate()
            assertEquals("\"fixture-$next\"", source.lastEtag)
            assertEquals(next, restarted.snapshot?.revision)
            assertEquals(changedName, restarted.snapshot?.product("en", "wholegrain-bread")?.name)
            assertTrue(source.requests.isEmpty())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun shoppingIconViewBoxUsesCatalogSeparators() {
        fun icon(viewBox: String) = readShoppingIcon("""
            <svg xmlns="http://www.w3.org/2000/svg" viewBox="$viewBox" fill="none" stroke="currentColor">
                <path d="M0 0h24"/>
            </svg>
        """.trimIndent().toByteArray())

        assertEquals(listOf(-1f, -2f, 24f, 24f), icon("-1,-2 2.4e1,24").viewBox)
        assertThrows(IllegalArgumentException::class.java) { icon("0,,0 24 24") }
    }

    @Test
    fun suggestionsMatchLocalizedNamesAndAliasesWithoutMergingSharedIcons() {
        val snapshot = ShoppingPublicationFixture().snapshot()
        val bread = checkNotNull(snapshot.product("it", "bread"))
        val wholegrain = checkNotNull(snapshot.product("it", "wholegrain-bread"))
        val exact = " PANe\t"
        assertEquals(listOf(ShoppingChoice.Catalog(bread), ShoppingChoice.Manual(exact), ShoppingChoice.Catalog(wholegrain)),
            shoppingChoices(snapshot, "it", exact))
        assertEquals(listOf(ShoppingChoice.Catalog(bread), ShoppingChoice.Manual("paGNOTta")),
            shoppingChoices(snapshot, "it", "paGNOTta"))
        assertEquals(listOf(ShoppingChoice.Catalog(wholegrain), ShoppingChoice.Manual("pane　 integrale")),
            shoppingChoices(snapshot, "it", "pane　 integrale"))
        assertEquals(listOf("br", "Bread", "Wholegrain bread"), shoppingChoices(snapshot, "en", "br").map { it.name })
        assertEquals(listOf("grAiN", "Wholegrain bread"), shoppingChoices(snapshot, "en", "grAiN").map { it.name })
        assertEquals(listOf(ShoppingChoice.Manual("Pagnotta")), shoppingChoices(snapshot, "en", "Pagnotta"))
        assertEquals(listOf(ShoppingChoice.Manual("Custom item")), shoppingChoices(null, "it", "Custom item"))
        assertTrue(shoppingChoices(snapshot, "it", "  ").isEmpty())
        assertSame(bread.icon, wholegrain.icon)
        assertEquals(listOf("1 pezzo", "2 pezzi", "500 g"), bread.presets.map { it.label("it") })
        assertEquals(listOf("0,5 pezzi"), wholegrain.presets.map { it.label("it") })
    }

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
    fun draftSendsPinnedContextAndUsesFinalInputSourcesAcrossCartRetry() = onMain {
        val contract = ShoppingContract()
        val source = ShoppingPublicationFixture()
        val draft = ShoppingItemDraft(source.snapshot(), "it")
        draft.query = "Pane"
        val selected = draft.choices().first() as ShoppingChoice.Catalog
        draft.select(selected)
        draft.selectPreset(selected.product.presets.last())
        assertEquals(42L, source.snapshot(42).revision)
        val posts = mutableListOf<HibiApiRequest>()
        val shopping = HibiShopping(SPACE) { call ->
            if (call.method == "GET") list(cart(CART, "Market")) else {
                posts += call
                if (posts.size == 1) throw failure(404, "shopping_not_found")
                when (posts.size) {
                    2 -> contract.reply("itemWithCatalogPreset", call)
                    5 -> contract.reply("itemWithManualPresetText", call)
                    6 -> contract.reply("itemWithOmittedText", call)
                    else -> JSONObject().put("id", LEGACY_ITEM).put("name", draft.choice?.name)
                }
            }
        }
        suspend fun save(item: ShoppingItemDraft) = shopping.addItem(CART, checkNotNull(item.choice).name,
            item.quantity, item.note, item.catalogContext())

        shopping.refresh()
        assertFalse(save(draft))
        assertEquals(HibiMessage("shopping.error.target_missing"), shopping.view.message)
        assertEquals(listOf(CART), shopping.view.carts?.map { it.id })
        assertTrue(save(draft))
        assertEquals(posts[0].body.toString(), posts[1].body.toString())
        assertEquals("bread", shopping.view.carts?.single()?.items?.single()?.catalogProductId)

        draft.editQuantity("500 g")
        draft.note = "Keep this note"
        assertTrue(save(draft))
        val typed = checkNotNull(posts[2].body)
        assertEquals("500 g", typed.getString("quantity"))
        assertEquals("Keep this note", typed.getString("note"))
        assertEquals("manual", typed.getJSONObject("catalogContext").getString("quantitySource"))

        draft.editQuantity(" ")
        assertTrue(save(draft))
        val cleared = checkNotNull(posts[3].body)
        assertFalse(cleared.has("quantity"))
        assertEquals("none", cleared.getJSONObject("catalogContext").getString("quantitySource"))

        draft.query = "Pagnotta"
        draft.select(draft.choices().filterIsInstance<ShoppingChoice.Manual>().single())
        assertEquals("Keep this note", draft.note)
        assertEquals("", draft.quantity)
        draft.note = ""
        draft.editQuantity("500 g")
        assertTrue(save(draft))
        val offline = ShoppingItemDraft(null, "en").apply { select(ShoppingChoice.Manual("Eggs")) }
        assertTrue(save(offline))
        assertEquals(6, posts.size)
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

    private fun onMain(timeoutMillis: Long = 5_000, block: suspend CoroutineScope.() -> Unit) = runBlocking {
        withTimeout(timeoutMillis) { withContext(Dispatchers.Main.immediate, block) }
    }

    private fun failure(status: Int, code: String) = HibiApiFailure(hibiApiError(status, code))
    private fun list(vararg carts: JSONObject) = JSONObject().put("carts", JSONArray(carts.toList()))
    private fun cart(id: String, name: String, vararg items: JSONObject) =
        JSONObject().put("id", id).put("name", name).put("items", JSONArray(items.toList()))

    internal class ShoppingPublicationFixture : ShoppingCatalogFetcher {
        private val examples = InstrumentationRegistry.getInstrumentation().context.assets
            .open("hibi-contracts/openapi.yaml").bufferedReader().use { JSONObject(it.readText()) }
            .getJSONObject("x-catalog-examples")
        private val objects = listOf("catalogProducts", "catalogItalian", "catalogEnglish", "catalogIcon")
            .map(examples::getJSONObject).associate { example ->
                example.getJSONObject("pathParameters").getString("sha256") to
                    example.getString("responseText").toByteArray()
            }.toMutableMap()
        val requests = mutableListOf<String>()
        var manifest: HibiCatalogDownload? = null
        var lastEtag: String? = null
        var reply: ((String) -> ByteArray)? = null

        fun publish(revision: Long, english: String? = null): String? {
            val document = JSONObject(examples.getJSONObject("catalogManifestV1").getJSONObject("response").toString())
            document.put("revision", revision)
            val digest = english?.toByteArray()?.let { bytes ->
                shoppingDigest(bytes).also { hash ->
                    objects[hash] = bytes
                    val files = document.getJSONArray("files")
                    (0 until files.length()).map(files::getJSONObject)
                        .single { it.getString("path") == "locales/en.json" }.put("sha256", hash)
                }
            }
            manifest = HibiCatalogDownload(document.toString().toByteArray(), "\"fixture-$revision\"")
            return digest
        }

        fun snapshot(revision: Long = 41): ShoppingCatalogSnapshot {
            publish(revision)
            val document = ShoppingManifest.read(checkNotNull(manifest).bytes)
            return ShoppingCatalogSnapshot.read(document) { objects.getValue(it.digest) }
        }

        fun bundleWithIconlessProduct(): ByteArray {
            publish(41)
            val document = JSONObject(checkNotNull(manifest).bytes.decodeToString())
            val files = document.getJSONArray("files")
            val output = ByteArrayOutputStream()
            val assets = mutableMapOf<String, ByteArray>()
            for (index in 0 until files.length()) {
                val file = files.getJSONObject(index)
                val original = objects.getValue(file.getString("sha256"))
                val bytes = when (file.getString("path")) {
                    "products.json" -> JSONObject(original.decodeToString()).apply {
                        getJSONArray("products").put(JSONObject().put("id", "salt"))
                    }.toString().toByteArray()
                    "locales/en.json", "locales/it.json" -> JSONObject(original.decodeToString()).apply {
                        put("salt", JSONObject().put("name", if (file.getString("path").endsWith("en.json")) "Salt" else "Sale"))
                    }.toString().toByteArray()
                    else -> original
                }
                val digest = shoppingDigest(bytes)
                file.put("sha256", digest)
                assets["objects/$digest"] = bytes
            }
            ZipOutputStream(output).use { zip ->
                (mapOf("manifest.json" to document.toString().toByteArray()) + assets).forEach { (path, bytes) ->
                    zip.putNextEntry(ZipEntry(path))
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
            return output.toByteArray()
        }

        override suspend fun shoppingManifest(etag: String?): HibiCatalogDownload? {
            lastEtag = etag
            return manifest
        }

        override suspend fun shoppingObject(digest: String, limit: Int, media: String): ByteArray {
            requests += digest
            return reply?.invoke(digest) ?: objects.getValue(digest)
        }
    }

    private class ShoppingContract {
        // Packaging this instrumentation APK first validates these exact examples against OpenAPI.
        private val document = asset("openapi.yaml")
        private val paths = document.getJSONObject("paths")
        private val examples = asset("shopping-examples.json")
        private fun example(name: String) = examples.optJSONObject(name) ?: document.getJSONObject("x-catalog-examples").getJSONObject(name)

        fun parameter(name: String, key: String): String =
            example(name).getJSONObject("pathParameters").getString(key)

        fun responseId(name: String): String = example(name).getJSONObject("response").getString("id")

        fun reply(name: String, call: HibiApiRequest): JSONObject {
            val example = example(name)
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
            value is Number -> value.toString().toBigDecimal().stripTrailingZeros()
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
