package io.calcifer.hibi.demo

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Locale

private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
private fun bundled(locale: String) = HibiBundledCatalogs.get(context, locale)
private const val origin = "https://fixture.invalid"
private const val signIn = "auth.sign_in"
private const val count = "shopping.item_count"

private fun catalog(locale: String, revision: Long, messages: String, schema: Int = 1): ByteArray =
    """{"locale":"$locale","schemaVersion":$schema,"revision":$revision,"messages":{$messages}}""".toByteArray()

private fun download(locale: String, revision: Long, text: String, etag: String = "\"rev-$revision\"") =
    HibiCatalogDownload(catalog(locale, revision, """"$signIn":"$text""""), etag)

@RunWith(AndroidJUnit4::class)
class HibiCatalogCoreTest {
    @Test fun selectsRegionalPreferenceAndHonorsAppOverride() {
        fun locales(vararg tags: String) = tags.map(Locale::forLanguageTag)
        assertEquals("it", selectHibiLocale(emptyList(), locales("fr-CA", "it-CH", "en-US")))
        assertEquals("en", selectHibiLocale(emptyList(), locales("en-GB", "it-IT")))
        assertEquals("en", selectHibiLocale(locales("en-GB"), locales("it-IT")))
        assertEquals("en", selectHibiLocale(emptyList(), locales("fr-CA", "ja-JP")))
    }

    @Test fun packagedTemplatesFormatCountsAndPreserveLiteralUserValues() {
        val italian = bundled("it")
        val english = bundled("en")
        fun items(snapshot: HibiCatalogSnapshot, value: Int) = snapshot.format(HibiMessage(count, mapOf("count" to value)))
        assertEquals(listOf("0 items", "1 item", "2 items"), (0..2).map { items(english, it) })
        assertEquals(listOf("0 articoli", "1 articolo", "2 articoli"), (0..2).map { items(italian, it) })
        val name = "Carlo's {list} #37"
        val cart = mapOf("cart" to name)
        assertTrue(italian.format(HibiMessage("shopping.confirm_delete_body", cart)).contains("«$name»"))
        assertTrue(english.format(HibiMessage("shopping.confirm_delete_body", cart)).contains("“$name”"))
        assertEquals("Aggiungi un articolo al carrello $name", italian.format(HibiMessage("shopping.add_item_in_cart", cart)))
        assertEquals("Fai già parte di uno spazio con questo nome.", italian.format(HibiMessage("spaces.error.name_conflict")))
        assertThrows(IllegalStateException::class.java) { italian.format(HibiMessage("unknown.label")) }
    }

    @Test fun validatesV1StrictlyAndHasSameLanguageFallback() {
        val base = bundled("it")
        val rev = base.revision + 1
        val valid = catalog("it", rev, """"$signIn":"Bentornato","future.key":"{new, unsupported, value}"""")
        val updated = parseHibiCatalog(valid, "it", base)
        assertEquals("Bentornato", updated.format(HibiMessage(signIn)))
        assertEquals("2 articoli", updated.format(HibiMessage(count, mapOf("count" to 2))))
        assertFalse(updated.templates.containsKey("future.key"))
        val invalid = listOf(
            catalog("en", rev, """"$signIn":"Hello""""),
            catalog("it", rev, """"$signIn":"Ciao"""", schema = 2),
            catalog("it", rev, """"$signIn":"Ciao {name}""""),
            catalog("it", rev, """"$count":"{count}""""),
            catalog("it", rev, """"$count":"{count, plural, another {#} other {# articoli}}""""),
            catalog("it", rev, """"$count":"{count, plural, one {} other {# articoli}}""""),
            catalog("it", rev, """"$signIn":"Apri }""""),
            catalog("it", rev, """"$signIn":"Accedi","$signIn":"Altro""""),
            catalog("it", rev, """"$signIn":"\uD800""""),
            valid + 'x'.code.toByte(),
            valid + 0xff.toByte(),
            valid.copyOf(HIBI_CATALOG_MAX_BYTES + 1),
        )
        invalid.forEach { assertThrows(Exception::class.java) { parseHibiCatalog(it, "it", base) } }
    }

    @Test fun conditionalChecksPersistTheNewestRevisionAndIgnoreFailures() = inCache { cache, _ ->
        onMain {
            val server = FakeServer()
            val updates = HibiCatalogUpdates(::bundled, cache, server, this)
            val base = bundled("it")
            val rev = base.revision + 1
            updates.select("it")
            val first = updates.revalidate()!!
            val request = server.requests.receive()
            assertSame(first, updates.revalidate())
            assertEquals("it", request.locale)
            assertNull(request.etag)
            assertTrue(server.requests.tryReceive().isFailure)
            request.answer.complete(download("it", rev, "Benvenuto"))
            first.join()
            assertEquals("Benvenuto", updates.snapshot.format(HibiMessage(signIn)))

            val restarted = HibiCatalogUpdates(::bundled, cache, server, this)
            restarted.select("it")
            assertEquals("Benvenuto", restarted.snapshot.format(HibiMessage(signIn)))
            for (result in listOf(
                null, // 304 or an unavailable service
                download("it", base.revision, "Vecchio"),
                download("it", rev, "Non sostituire"),
                download("en", rev + 1, "Wrong locale"),
                HibiCatalogDownload(catalog("it", rev + 1, """"$signIn":"Ciao"""", schema = 2), null),
                download("it", rev + 1, "Ciao {bad}"),
            )) {
                val check = restarted.revalidate()!!
                val next = server.requests.receive()
                assertEquals("\"rev-$rev\"", next.etag)
                next.answer.complete(result)
                check.join()
                assertEquals("Benvenuto", restarted.snapshot.format(HibiMessage(signIn)))
            }
            val failure = restarted.revalidate()!!
            server.requests.receive().answer.completeExceptionally(IOException("fixture offline"))
            failure.join()
            assertEquals(rev, restarted.snapshot.revision)

            val newerBundle = HibiCatalogSnapshot("it", rev + 1, base.templates)
            val afterUpgrade = HibiCatalogUpdates({ newerBundle }, cache, null, this)
            afterUpgrade.select("it")
            assertEquals(rev + 1, afterUpgrade.snapshot.revision)
            assertEquals("Accedi", afterUpgrade.snapshot.format(HibiMessage(signIn)))
            assertNull(afterUpgrade.revalidate())
        }
    }

    @Test fun ignoresFormerLocaleAndReconcilesConcurrentCacheCommit() = inCache { cache, _ ->
        onMain {
            val server = FakeServer()
            val updates = HibiCatalogUpdates(::bundled, cache, server, this)
            val base = bundled("it")
            val rev = base.revision + 1
            updates.select("it")
            val former = updates.revalidate()!!
            val formerRequest = server.requests.receive()
            assertTrue(updates.select("en"))
            assertFalse(updates.select("en"))
            val english = updates.revalidate()!!
            val englishRequest = server.requests.receive()
            assertEquals("en", englishRequest.locale)
            formerRequest.answer.complete(download("it", rev + 2, "Obsoleto"))
            former.join()
            assertEquals("en", updates.snapshot.locale)
            assertNull(cache.read(base))
            englishRequest.answer.complete(null)
            english.join()

            updates.select("it")
            val back = updates.revalidate()!!
            val freshRequest = server.requests.receive()
            assertEquals("it", freshRequest.locale)
            val committed = download("it", rev, "Da disco")
            withContext(Dispatchers.IO) {
                cache.install(base, parseHibiCatalog(committed.bytes, "it", base), committed) {}
            }
            freshRequest.answer.complete(download("it", rev, "Stessa revisione"))
            back.join()
            assertEquals("Da disco", updates.snapshot.format(HibiMessage(signIn)))
        }
    }

    @Test fun cacheIsOriginAndLocaleScopedAndCorruptionFallsBack() = inCache { cache, directory ->
        val base = bundled("it")
        val response = download("it", base.revision + 1, "A presto")
        cache.install(base, parseHibiCatalog(response.bytes, "it", base), response) {}
        assertNull(cache.read(bundled("en")))
        assertNull(HibiCatalogCache(directory, "https://other.invalid").read(base))
        directory.walkTopDown().single { it.extension == "catalog" }.writeBytes(byteArrayOf(0, 5, 1))
        assertNull(cache.read(base))
    }

    @Test fun transportOnlyBuildsExactHttpsCatalogUrlsAndSendsEntityTags() {
        assertEquals("https://localhost:18443/api/v1/i18n/android?locale=it", hibiCatalogUrl("https://localhost:18443", "it"))
        for (invalid in listOf("http://fixture.invalid", "https://fixture.invalid/api", "https://fixture.invalid?x=1")) {
            assertThrows(IllegalArgumentException::class.java) { hibiCatalogUrl(invalid, "it") }
        }
        assertThrows(IllegalArgumentException::class.java) { hibiCatalogUrl(origin, "it-IT") }
        assertEquals("W/\"catalog\"", "W/\"catalog\"".usableHibiEtag())
        assertNull("\"bad\"\r\nX-Test: bad".usableHibiEtag())
        assertNull("*".usableHibiEtag())
    }

    private fun onMain(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        withTimeout(10_000) { withContext(Dispatchers.Main, block) }
    }

    private class FakeServer : HibiCatalogFetcher {
        class Request(val locale: String, val etag: String?, val answer: CompletableDeferred<HibiCatalogDownload?>)
        val requests = Channel<Request>(Channel.UNLIMITED)
        override suspend fun fetch(locale: String, etag: String?): HibiCatalogDownload? {
            val answer = CompletableDeferred<HibiCatalogDownload?>()
            requests.send(Request(locale, etag, answer))
            // Exercise a late callback even after the client has superseded its check.
            return withContext(NonCancellable) { withTimeout(6_000) { answer.await() } }
        }
    }
}

@RunWith(AndroidJUnit4::class)
class HibiCatalogComposeTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun catalogRevisionRecomposesTextWithoutRecreatingDraft() = inCache { cache, _ ->
        val scope = CoroutineScope(Dispatchers.Main)
        val answer = CompletableDeferred<HibiCatalogDownload?>()
        val server = HibiCatalogFetcher { _, _ -> answer.await() }
        val updates = HibiCatalogUpdates(::bundled, cache, server, scope)
        compose.runOnUiThread {
            updates.select("en")
            compose.activity.setContent {
                CompositionLocalProvider(LocalHibiCatalog provides { updates.snapshot }) {
                    var draft by remember { mutableStateOf("") }
                    Column {
                        BasicText(hibiText(signIn), Modifier.testTag("catalog-copy"))
                        BasicTextField(draft, { draft = it }, Modifier.testTag("catalog-draft"))
                    }
                }
            }
        }
        compose.onNodeWithText("Sign in").assertIsDisplayed()
        compose.onNodeWithTag("catalog-draft").performTextInput("Groceries")
        compose.runOnIdle { updates.revalidate() }
        answer.complete(download("en", bundled("en").revision + 1, "New sign-in copy"))
        compose.waitUntil(5_000) { compose.onAllNodes(androidx.compose.ui.test.hasText("New sign-in copy")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("catalog-copy").assertTextEquals("New sign-in copy")
        compose.onNodeWithTag("catalog-draft").assertTextEquals("Groceries")
    }
}

private fun inCache(block: (HibiCatalogCache, File) -> Unit) {
    val directory = Files.createTempDirectory(context.cacheDir.toPath(), "hibi-catalog-core-").toFile()
    try {
        block(HibiCatalogCache(directory, origin), directory)
    } finally {
        directory.deleteRecursively()
    }
}
