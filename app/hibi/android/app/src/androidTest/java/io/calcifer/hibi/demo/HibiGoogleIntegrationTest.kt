package io.calcifer.hibi.demo

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.TrustManagerFactory

private const val ORIGIN = "https://localhost:18443"
private const val FIXTURE_PACKAGE = "io.calcifer.hibi.fixture"
private const val MEMBER_SPACE = "Google fixture market space"
private const val MEMBER_CART = "Google fixture market cart"
private const val SHARED_CART = "Google fixture shared cart"
private const val PRODUCT = "wholegrain-bread"
private const val ITEM_NOTE = "Fixture note"

// These checks exercise state without mounting a Compose view to drive snapshot notifications.
private suspend fun <T> awaitState(read: () -> T, ready: (T) -> Boolean): T {
    while (true) {
        val state = read()
        if (ready(state)) return state
        delay(10)
    }
}

@RunWith(AndroidJUnit4::class)
class HibiGoogleIntegrationTest {
    private var stage = "checking the isolated target"

    @Test fun signInAndPersist() = fixtureCheck("signInAndPersist") { context ->
        stage = "exchanging a fixture assertion for a Hibi session"
        val member = FixtureSession(context, Identity.MEMBER, reportStage = { stage = it })
        member.signIn()
        check(member.transport.refreshes.get() == 0)

        stage = "loading the offline Shopping seed and the published catalog"
        val seed = hibiShoppingCatalog(context, useNetwork = false)
        seed.revalidate()
        check(seed.snapshot?.product("en", PRODUCT)?.icon != null)
        val manifest = checkNotNull(FixtureCatalog.shoppingManifest(null))
        val published = ShoppingManifest.read(manifest.bytes)
        val directory = context.filesDir.resolve("google-fixture-shopping")
        val bundled = { context.assets.open("hibi-shopping-catalog.zip") }
        val online = HibiShoppingCatalogUpdates(directory, bundled, FixtureCatalog)
        online.revalidate()
        val catalog = checkNotNull(online.snapshot)
        check(catalog.revision == published.revision && catalog.revision >= checkNotNull(seed.snapshot).revision)
        val afterRestart = HibiShoppingCatalogUpdates(directory, bundled, transport = null)
        afterRestart.revalidate()
        check(afterRestart.snapshot?.revision == published.revision)
        check(FixtureCatalog.shoppingManifest(checkNotNull(manifest.etag)) == null)

        stage = "creating a protected space and adding a catalog item to Shopping"
        val spaces = checkNotNull(member.auth.spaces)
        check(spaces.reloadMemberships())
        val space = changeMembership { done, failed -> spaces.create(MEMBER_SPACE, done, failed) }
        val shopping = HibiShopping(space, member.auth::requestApi)
        shopping.refresh()
        check(shopping.view.carts?.isEmpty() == true)
        check(shopping.createCart(MEMBER_CART))
        val cartId = checkNotNull(shopping.view.carts).single().id
        val draft = ShoppingItemDraft(catalog, "en").apply { query = "Wholegrain bread" }
        val choice = draft.choices().filterIsInstance<ShoppingChoice.Catalog>().single { it.product.id == PRODUCT }
        draft.select(choice)
        draft.selectPreset(choice.product.presets.first())
        check(shopping.addItem(cartId, choice.name, draft.quantity, ITEM_NOTE, draft.catalogContext()))
        shopping.refresh()
        val cart = memberCart(shopping)
        val item = cart.items.single()
        check(item.name == choice.name && item.quantity == draft.quantity && item.catalogProductId == PRODUCT)

        stage = "verifying the private Keystore record before restart"
        val fingerprint = continuity(spaces, space, cart)
        withContext(Dispatchers.IO) {
            val refresh = checkNotNull(member.store.read())
            check(!member.record.readText(Charsets.ISO_8859_1).contains(refresh))
            val keystore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            check(checkNotNull(keystore.getKey(member.record.name, null)).encoded == null)
            // Only a digest of disposable resource IDs is needed to compare across processes.
            context.continuityFile().writeBytes(fingerprint)
        }
    }

    @Test fun restoreAndRenewConcurrently() = fixtureCheck("restoreAndRenewConcurrently") { context ->
        stage = "silently restoring the persisted session on foreground"
        // The host force-stops the target between these phases, retaining its private app data.
        val member = FixtureSession(context, Identity.MEMBER)
        val initial = checkNotNull(member.savedRefresh())
        member.auth.foreground()
        check(member.settled().let { it.signedIn && it.message == null })
        check(member.transport.refreshes.get() == 1)
        val restored = checkNotNull(member.savedRefresh())
        check(restored != initial)

        stage = "checking the restored account and Shopping state"
        val spaces = checkNotNull(member.auth.spaces)
        check(spaces.reloadMemberships())
        val space = checkNotNull(spaces.view.memberships).single { it.name == MEMBER_SPACE }.id
        val shopping = HibiShopping(space, member.auth::requestApi)
        shopping.refresh()
        val cart = memberCart(shopping)
        val expected = withContext(Dispatchers.IO) { context.continuityFile().readBytes() }
        check(continuity(spaces, space, cart).contentEquals(expected))

        stage = "coordinating one renewal across overlapping spaces and Shopping requests"
        check(member.transport.refreshes.get() == 1)
        member.clockOffset = member.transport.refreshLifetimeMs.get().also { check(it > 0) }
        coroutineScope {
            // Both start on Main in the same turn, before any rotation can return from IO.
            val memberships = async(start = CoroutineStart.UNDISPATCHED) { spaces.reloadMemberships() }
            val carts = async(start = CoroutineStart.UNDISPATCHED) { shopping.refresh() }
            check(memberships.await())
            carts.await()
        }
        check(spaces.view.memberships?.any { it.id == space } == true)
        check(memberCart(shopping) == cart)
        check(member.auth.view.signedIn && member.transport.refreshes.get() == 2)
        check(checkNotNull(member.savedRefresh()) != restored)
    }

    @Test fun denyWithoutChangingState() = fixtureCheck("denyWithoutChangingState") { context ->
        stage = "setting up Shopping for an approved creator"
        val creator = FixtureSession(context, Identity.CREATOR)
        creator.signIn()
        val creatorSpaces = checkNotNull(creator.auth.spaces)
        val space = changeMembership { done, failed -> creatorSpaces.create("Google fixture shared space", done, failed) }
        val ownerShopping = HibiShopping(space, creator.auth::requestApi)
        check(ownerShopping.createCart(SHARED_CART))
        val baseline = checkNotNull(ownerShopping.view.carts).single()
        check(baseline.name == SHARED_CART)

        stage = "denying the unapproved assertion without creating local session state"
        val denied = FixtureSession(context, Identity.NONMEMBER)
        denied.signIn(approved = false)
        check(denied.auth.spaces == null && denied.savedRefresh() == null)
        check(denied.transport.refreshes.get() == 0)

        stage = "denying Shopping reads and writes without space membership"
        val recipient = FixtureSession(context, Identity.RECIPIENT)
        recipient.signIn()
        val recipientSpaces = checkNotNull(recipient.auth.spaces)
        check(recipientSpaces.reloadMemberships())
        check(recipientSpaces.view.accountId != creatorSpaces.view.accountId)
        check(recipientSpaces.view.memberships?.none { it.id == space } == true)
        val recipientShopping = HibiShopping(space, recipient.auth::requestApi)
        recipientShopping.refresh()
        check(recipientShopping.view.carts == null && recipientShopping.view.message == HibiApiError.SPACE_NOT_FOUND.uiMessage)
        val mutationDenied = try {
            recipient.auth.requestApi(HibiApiRequest.addItem(space, baseline.id, "Not a member", null, null, null))
            false
        } catch (failure: HibiApiFailure) {
            failure.error == HibiApiError.SHOPPING_NOT_FOUND
        }
        check(mutationDenied)
        check(recipient.auth.view.signedIn && recipient.transport.refreshes.get() == 0)
        ownerShopping.refresh()
        check(ownerShopping.view.message == null && ownerShopping.view.carts == listOf(baseline))

        stage = "reading the same Shopping cart after accepting a real invitation"
        creatorSpaces.select(space)
        val selected = awaitState({ creatorSpaces.view }) {
            !it.spaceBusy && (it.invitations != null || it.spaceMessage != null || it.membershipMessage != null)
        }
        check(selected.invitations != null && selected.spaceMessage == null)
        creatorSpaces.issue(space)
        val issued = checkNotNull(awaitState({ creatorSpaces.view }) {
            !it.spaceBusy && (it.issued != null || it.spaceMessage != null || it.membershipMessage != null)
        }.issued)
        check(changeMembership { done, failed -> recipientSpaces.accept(issued.code, done, failed) } == space)
        recipientShopping.refresh()
        check(recipientShopping.view.message == null && recipientShopping.view.carts == listOf(baseline))
    }

    @Test fun deleteAccountAcrossSessions() = fixtureCheck("deleteAccountAcrossSessions") { context ->
        val owner = FixtureSession(context, Identity.DELETER)
        val otherDevice = FixtureSession(context, Identity.DELETER, storeSuffix = "-other")
        val survivor = FixtureSession(context, Identity.SURVIVOR)
        owner.signIn()
        otherDevice.signIn()
        survivor.signIn()
        stage = "creating shared data for the deletion fixture"
        val spaces = checkNotNull(owner.auth.spaces)
        check(spaces.reloadMemberships())
        val original = checkNotNull(spaces.view.accountId)
        val space = changeMembership { done, failed -> spaces.create("Deletion fixture", done, failed) }
        spaces.select(space)
        check(awaitState({ spaces.view }) { !it.spaceBusy && it.invitations != null }.spaceMessage == null)
        spaces.issue(space)
        val code = checkNotNull(awaitState({ spaces.view }) { !it.spaceBusy && it.issued != null }.issued).code
        check(changeMembership { done, failed -> checkNotNull(survivor.auth.spaces).accept(code, done, failed) } == space)
        val shopping = HibiShopping(space, survivor.auth::requestApi)
        check(shopping.createCart("Surviving cart"))
        val survivorCart = checkNotNull(shopping.view.carts).single()
        stage = "verifying account deletion and all-session revocation"
        check(otherDevice.auth.requestApi(HibiApiRequest.account()).getString("account_id") == original)
        val result = CompletableDeferred<String>()
        owner.auth.deleteAccount { result.complete(it) }
        check(result.await() == original)
        check(owner.settled().let { !it.signedIn && it.message == HibiMessage("account_deletion.completed") })
        check(owner.savedRefresh() == null)
        try {
            otherDevice.auth.requestApi(HibiApiRequest.spaces())
            error("Deleted session unexpectedly remained usable")
        } catch (_: HibiSessionFailure) {
            check(!otherDevice.auth.view.signedIn)
        }
        shopping.refresh()
        check(shopping.view.carts == listOf(survivorCart))
        withContext(Dispatchers.IO) { context.deletionContinuityFile().writeBytes(accountDigest(original)) }
    }

    @Test fun registerAfterDeletion() = fixtureCheck("registerAfterDeletion") { context ->
        val owner = FixtureSession(context, Identity.DELETER)
        owner.signIn()
        stage = "checking the newly admitted account has no inherited state"
        val spaces = checkNotNull(owner.auth.spaces)
        check(spaces.reloadMemberships())
        check(spaces.view.memberships?.isEmpty() == true)
        val digest = accountDigest(checkNotNull(spaces.view.accountId))
        check(!withContext(Dispatchers.IO) { context.deletionContinuityFile().readBytes() }.contentEquals(digest))
    }

    private fun Context.deletionContinuityFile() = noBackupFilesDir.resolve("hibi-google-fixture-deletion")
    private fun accountDigest(id: String) = MessageDigest.getInstance("SHA-256").digest(id.encodeToByteArray())

    private fun fixtureCheck(methodName: String, checkOutcome: suspend (Context) -> Unit) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("hibiGoogleFixture") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        try {
            check(BuildConfig.HIBI_API == ORIGIN && context.packageName == FIXTURE_PACKAGE)
            val previous = HttpsURLConnection.getDefaultSSLSocketFactory()
            try {
                HttpsURLConnection.setDefaultSSLSocketFactory(fixtureTls(context).socketFactory)
                runBlocking {
                    withTimeout(90_000) {
                        stage = "connecting to the public fixture catalog"
                        withContext(Dispatchers.IO) {
                            try {
                                hibiJson("$ORIGIN/api/v1/i18n/android?locale=en")
                            } catch (_: SSLHandshakeException) {
                                stage = "validating the fixture HTTPS certificate"
                                error(stage)
                            } catch (_: ConnectException) {
                                stage = "opening the reversed fixture connection"
                                error(stage)
                            } catch (_: SocketTimeoutException) {
                                stage = "waiting for the reversed fixture connection"
                                error(stage)
                            }
                        }
                        withContext(Dispatchers.Main.immediate) { checkOutcome(context) }
                    }
                }
            } finally {
                HttpsURLConnection.setDefaultSSLSocketFactory(previous)
            }
        } catch (_: Exception) {
            throw AssertionError("Hibi Google fixture failed at: $stage")
        } catch (_: AssertionError) {
            // Neither transport/parser failures nor assertion values belong in instrumentation output.
            throw AssertionError("Hibi Google fixture failed at: $stage")
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(Activity.RESULT_OK, Bundle().apply { putString("hibiResult", methodName) })
    }

    // HttpEngine uses platform trust, so use the process-local fixture TLS for this test's catalog fetches.
    // The production catalog reader, asset verification and disk cache are unchanged.
    private object FixtureCatalog : ShoppingCatalogFetcher {
        override suspend fun shoppingManifest(etag: String?) = download(
            "/api/v1/shopping/catalog/manifest?schemaVersion=1", etag, HIBI_SHOPPING_MANIFEST_LIMIT, "application/json",
        )

        override suspend fun shoppingObject(digest: String, limit: Int, media: String): ByteArray? {
            check(hibiShoppingDigest.matches(digest))
            return download("/api/v1/shopping/catalog/files/$digest", null, limit, media)?.bytes
        }

        private suspend fun download(path: String, etag: String?, limit: Int, media: String) = withContext(Dispatchers.IO) {
            val connection = URI(ORIGIN + path).toURL().openConnection() as HttpsURLConnection
            try {
                connection.connectTimeout = 8_000
                connection.readTimeout = 8_000
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.setRequestProperty("Accept", media)
                etag?.let { connection.setRequestProperty("If-None-Match", it) }
                when (val status = connection.responseCode) {
                    304 -> null
                    200 -> HibiCatalogDownload(
                        connection.inputStream.use { it.readNBytes(limit + 1) }.also { check(it.size in 1..limit) },
                        connection.getHeaderField("ETag").usableHibiEtag(),
                    )
                    else -> throw HibiHttpStatus(status)
                }
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun fixtureTls(context: Context): SSLContext {
        val ca = context.filesDir.resolve("hibi-google-fixture-ca.pem").inputStream().use {
            CertificateFactory.getInstance("X.509").generateCertificate(it)
        }
        val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setCertificateEntry("fixture-ca", ca)
        }
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
        return SSLContext.getInstance("TLS").apply { init(null, factory.trustManagers, null) }
    }

    private suspend fun changeMembership(change: ((String) -> Unit, (HibiMessage) -> Unit) -> Unit): String {
        val result = CompletableDeferred<String?>()
        change({ result.complete(it) }, { result.complete(null) })
        return checkNotNull(result.await())
    }

    private fun memberCart(shopping: HibiShopping): HibiShoppingCart {
        check(shopping.view.message == null)
        val cart = checkNotNull(shopping.view.carts).single()
        check(cart.name == MEMBER_CART)
        check(cart.items.single().let { it.note == ITEM_NOTE && it.catalogProductId == PRODUCT })
        return cart
    }

    private fun Context.continuityFile() = noBackupFilesDir.resolve("hibi-google-fixture-continuity")

    private fun continuity(spaces: HibiSpaces, space: String, cart: HibiShoppingCart): ByteArray =
        MessageDigest.getInstance("SHA-256")
            .digest(listOf(checkNotNull(spaces.view.accountId), space, cart.id, cart.items.single().id)
                .joinToString("\u0000").toByteArray())

    private enum class Identity(val fixtureName: String) {
        MEMBER("member"), NONMEMBER("nonmember"), CREATOR("creator"), RECIPIENT("recipient"),
        DELETER("deleter"), SURVIVOR("survivor"),
    }

    private class FixtureSession(
        context: Context, private val identity: Identity, private val reportStage: (String) -> Unit = {},
        storeSuffix: String = "",
    ) {
        private val storeName = "hibi-google-fixture-${identity.fixtureName}$storeSuffix"
        val record = context.noBackupFilesDir.resolve(storeName)
        val store = hibiSessionRefreshStore(context, ORIGIN, "hibi-google-fixture", storeName)
        val transport = ObservedTransport(HibiSessionClient(ORIGIN), reportStage)
        var clockOffset = 0L
        private fun now() = SystemClock.elapsedRealtime() + clockOffset
        val auth = HibiAuth(null, transport, ::now, store, enabled = true, revocable = true,
            canDeleteAccount = identity == Identity.DELETER)

        suspend fun settled(): HibiView = awaitState({ auth.view }) { !it.busy }

        suspend fun savedRefresh() = withContext(Dispatchers.IO) { store.read() }

        suspend fun signIn(approved: Boolean = true) {
            reportStage("initializing the signed-out session")
            auth.foreground()
            check(settled().let { !it.signedIn && it.message == null })
            auth.startAssertionSignIn(transport, ::now) { nonce ->
                reportStage("obtaining the disposable identity assertion")
                withContext(Dispatchers.IO) {
                    hibiJson("$ORIGIN/__hibi_fixture/google/assertion", method = "POST",
                        body = JSONObject().put("nonce", nonce).put("identity", identity.fixtureName).toString())
                        .getString("id_token")
                }
            }
            val result = settled()
            check(transport.exchanges.get() == 1)
            check(result.signedIn == approved)
            check(result.message == if (approved) null else HibiMessage("auth.error.access_denied"))
        }
    }

    // Count the calls without substituting any results from the real session API.
    private class ObservedTransport(
        private val client: HibiSessionClient, private val reportStage: (String) -> Unit,
    ) : HibiAssertionTransport by client {
        val exchanges = AtomicInteger()
        val refreshes = AtomicInteger()
        val refreshLifetimeMs = AtomicLong()

        override fun challenge(): HibiChallenge {
            reportStage("requesting the Hibi nonce")
            return client.challenge()
        }

        override fun exchange(assertion: String, activationCode: String?): HibiTokens {
            reportStage("submitting the disposable identity assertion")
            exchanges.incrementAndGet()
            return client.exchange(assertion, activationCode).also { reportStage("saving the Hibi credential") }
        }

        override fun refresh(credential: String): HibiTokens {
            refreshes.incrementAndGet()
            return client.refresh(credential).also { refreshLifetimeMs.set(it.lifetimeMs) }
        }
    }
}
