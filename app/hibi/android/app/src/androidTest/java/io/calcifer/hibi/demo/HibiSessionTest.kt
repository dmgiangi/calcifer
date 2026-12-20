package io.calcifer.hibi.demo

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
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(AndroidJUnit4::class)
class HibiSessionTest {
    private val config = HibiEndpoints("https://issuer.example.test", "https://api.example.test", "fixture:/callback")
    private val now = AtomicLong(10_000)
    private val fakeStore = MemoryStore()
    private val transport = TestTransport()

    private fun owner() = HibiAuth(config, transport, now::get, fakeStore)

    private fun onMain(block: suspend () -> Unit) = runBlocking {
        withTimeout(12_000) { withContext(Dispatchers.Main.immediate) { block() } }
    }

    private suspend fun HibiAuth.listSpaces() = requestApi(HibiApiRequest.spaces()).getJSONArray("spaces")

    private suspend fun restore(auth: HibiAuth) {
        auth.foreground()
        assertEquals(0, auth.listSpaces().length())
    }

    @Test fun concurrentExpirySharesRotationAndReleasesAccessOnlyAfterCommit() = onMain {
        val auth = owner()
        restore(auth)
        now.addAndGet(1_000)
        val response = Gate()
        val commit = Gate()
        transport.renew = { step ->
            assertTrue(fakeStore.unresolved)
            if (step == 2) response.stop()
            rotated(step)
        }
        fakeStore.beforeSave = { commit.stop() }

        coroutineScope {
            val first = async { auth.listSpaces() }
            response.entered.await()
            val second = async(start = CoroutineStart.UNDISPATCHED) { auth.listSpaces() }
            try {
                assertEquals(2, transport.renewals.get()) // One restoration, one for the expired access.
                response.release()
                commit.entered.await()
                assertTrue(fakeStore.unresolved)
                assertEquals(1, transport.requests.get()) // The restoration's first API request only.
            } finally {
                response.release()
                commit.release()
            }
            assertEquals(0, first.await().length())
            assertEquals(0, second.await().length())
        }
        fakeStore.beforeSave = {}
        assertFalse(fakeStore.unresolved)
        restore(owner()) // A fresh owner redeems the persisted successor, not either prior token.
        assertEquals(3, transport.renewals.get())
        assertEquals(4, transport.requests.get())
    }

    @Test fun stale401UsesReplacementAnd403DoesNotRefresh() = onMain {
        val auth = owner()
        restore(auth)
        val stale = Gate()
        transport.apiCall = { token, call ->
            if (token == access(1)) {
                stale.stop()
                throw HibiUnauthorized()
            }
            check(token == access(2))
            emptySpacesApi(call)
        }
        coroutineScope {
            val older = async { auth.listSpaces() }
            stale.entered.await()
            try {
                now.addAndGet(1_000)
                assertEquals(0, auth.listSpaces().length())
            } finally {
                stale.release()
            }
            assertEquals(0, older.await().length())
        }
        assertEquals(4, transport.requests.get()) // Initial read, stale 401, new read, retry.
        assertEquals(2, transport.renewals.get())
        transport.apiCall = { _, _ -> throw HibiForbidden() }
        expectFailure("auth.error.access_denied") { auth.listSpaces() }
        assertEquals(5, transport.requests.get())
        assertEquals(2, transport.renewals.get())
        assertTrue(auth.view.signedIn)
    }

    @Test fun unresolvedRecordAfterProcessLossIsNeverRedeemedAgain() = onMain {
        val auth = owner()
        val reply = Gate()
        transport.renew = { reply.stop(); throw IOException() }
        coroutineScope {
            auth.foreground()
            val call = async(start = CoroutineStart.UNDISPATCHED) {
                expectFailure("auth.error.renewal") { auth.listSpaces() }
            }
            reply.entered.await()
            try {
                // A new owner sees only the durable state at the point the process would die.
                val snapshot = fakeStore.snapshot()
                val restartedTransport = TestTransport()
                val restarted = HibiAuth(config, restartedTransport, now::get, snapshot, worker = Dispatchers.Unconfined)
                restarted.foreground()
                assertFalse(restarted.view.signedIn)
                assertEquals(HibiMessage("auth.error.renewal"), restarted.view.message)
                assertEquals(0, restartedTransport.renewals.get())
            } finally {
                reply.release()
            }
            call.await()
        }
        assertEquals(1, transport.renewals.get())
        assertFalse(auth.view.signedIn)
    }

    @Test fun preSendFailureKeepsCredentialButRejectionRequiresSignIn() = onMain {
        val auth = owner()
        transport.renew = { throw HibiRefreshNotSent() }
        auth.foreground()
        expectFailure("auth.error.network") { auth.listSpaces() }
        assertTrue(fakeStore.credential == credential(0))
        assertTrue(auth.view.signedIn)
        transport.renew = { throw HibiRefreshRejected() }
        expectFailure("auth.error.denied") { auth.listSpaces() }
        expectFailure("auth.error.expired") { auth.listSpaces() }
        assertEquals(2, transport.renewals.get())
        assertEquals(0, transport.requests.get())
        assertFalse(auth.view.signedIn)
    }

    @Test fun aFailedReplacementNeverReleasesAccess() = onMain {
        val commit = Gate()
        fakeStore.beforeSave = { commit.stop(); throw IOException() }
        val auth = owner()
        coroutineScope {
            auth.foreground()
            val call = async(start = CoroutineStart.UNDISPATCHED) {
                expectFailure("auth.error.renewal") { auth.listSpaces() }
            }
            try {
                commit.entered.await()
                assertEquals(0, transport.requests.get())
            } finally {
                commit.release()
            }
            call.await()
        }
        assertEquals(0, transport.requests.get())
        assertFalse(auth.view.signedIn)
    }

    @Test fun signOutCannotBeUndoneByLateRotation() = onMain {
        val auth = HibiAuth(null, transport, now::get, fakeStore, enabled = true, revocable = true)
        val reply = Gate()
        transport.renew = { step -> reply.stop(); rotated(step) }
        coroutineScope {
            auth.foreground()
            val call = async(start = CoroutineStart.UNDISPATCHED) {
                expectFailure("auth.error.expired") { auth.listSpaces() }
            }
            reply.entered.await()
            try {
                auth.signOut()
                fakeStore.cleared.await()
                assertTrue(transport.revoked.await() == credential(0))
            } finally {
                reply.release()
            }
            call.await()
        }
        assertTrue(fakeStore.credential == null)
        assertFalse(fakeStore.unresolved)
        assertEquals(0, transport.requests.get())
        assertFalse(auth.view.signedIn)
    }

    @Test fun confirmedDeletionSendsOnceClearsStorageAndRejectsLateReplies() = onMain {
        val auth = HibiAuth(config, transport, now::get, fakeStore, canDeleteAccount = true)
        restore(auth)
        val deletion = Gate()
        val lateRead = Gate()
        val submissions = AtomicInteger()
        val confirmed = CompletableDeferred<Unit>()
        transport.apiCall = { _, call ->
            if (call.method == "DELETE") {
                check(call.path == "/api/v1/account" && call.body == null && call.success == 204)
                submissions.incrementAndGet()
                deletion.stop()
                JSONObject()
            } else {
                if (call.path == "/api/v1/spaces") lateRead.stop()
                emptySpacesApi(call)
            }
        }
        coroutineScope {
            val read = async { expectFailure("auth.error.expired") { auth.listSpaces() } }
            try {
                lateRead.entered.await()
                auth.deleteAccount { confirmed.complete(Unit) }
                deletion.entered.await()
                auth.deleteAccount { error("Duplicate confirmation") }
                assertEquals(HibiDeletionState.Pending, auth.view.deletion)
                assertFalse(confirmed.isCompleted)
                assertEquals(1, submissions.get())
                deletion.release()
                confirmed.await()
                fakeStore.cleared.await()
                assertEquals(HibiMessage("account_deletion.completed"), auth.view.message)
                assertFalse(auth.view.signedIn)
                assertTrue(auth.spaces == null)
                val restarted = HibiAuth(config, transport, now::get, fakeStore, worker = Dispatchers.Unconfined)
                restarted.foreground()
                assertFalse(restarted.view.signedIn)
                assertEquals(1, transport.renewals.get())
            } finally {
                deletion.release()
                lateRead.release()
            }
            read.await()
        }
    }

    @Test fun googleSessionPayloadOmitsAbsentCodeAndRejectsMalformedCodes() {
        val assertion = "fixture-assertion"
        assertEquals("{\"id_token\":\"fixture-assertion\"}", hibiGoogleSessionBody(assertion, null))
        val activation = "0123456789abcdef".repeat(4)
        val payload = JSONObject(hibiGoogleSessionBody(assertion, activation))
        assertEquals(setOf("id_token", "activation_code"), payload.keys().asSequence().toSet())
        assertTrue(payload.getString("id_token") == assertion && payload.getString("activation_code") == activation)
        for (malformed in listOf("", activation.dropLast(1), "$activation\n", " ${activation.drop(1)}",
            activation.uppercase(), "\uFF10${activation.drop(1)}", "g${activation.drop(1)}")) {
            assertTrue(runCatching { hibiGoogleSessionBody(assertion, malformed) }.exceptionOrNull() is IllegalArgumentException)
        }
    }

    @Test fun canceledOrExpiredAssertionCanBeRetriedWithoutPersistingIt() = onMain {
        fakeStore.credential = null
        val activation = "0123456789abcdef".repeat(4)
        val challenges = AtomicInteger()
        val exchanges = AtomicInteger()
        val adapter = object : HibiAssertionTransport, HibiTransport by transport {
            override fun challenge(): HibiChallenge {
                challenges.incrementAndGet()
                return HibiChallenge("fixture-nonce", 100)
            }
            override fun exchange(assertion: String, activationCode: String?): HibiTokens {
                check(assertion == "fixture-assertion" && activationCode == null)
                exchanges.incrementAndGet()
                return rotated(1)
            }
        }
        val auth = HibiAuth(null, adapter, now::get, fakeStore, enabled = true, revocable = true)
        suspend fun finished(): HibiView {
            while (auth.view.busy) delay(10)
            return auth.view
        }

        val invalid = runCatching { auth.startAssertionSignIn(adapter, now::get, "invalid") { error("Unexpected chooser") } }
        assertTrue(invalid.exceptionOrNull() is IllegalArgumentException)
        assertEquals(0, challenges.get())
        auth.startAssertionSignIn(adapter, now::get, activation) {
            throw HibiSessionFailure(HibiMessage("auth.error.canceled"))
        }
        assertEquals(HibiMessage("auth.error.canceled"), finished().message)
        auth.startAssertionSignIn(adapter, now::get, activation) {
            now.addAndGet(100)
            "expired-assertion"
        }
        assertEquals(HibiMessage("auth.error.invalid_response"), finished().message)
        assertFalse(auth.view.signedIn)
        assertEquals(0, exchanges.get())
        assertTrue(fakeStore.credential == null)

        auth.startAssertionSignIn(adapter, now::get) { nonce ->
            check(nonce == "fixture-nonce")
            "fixture-assertion"
        }
        assertTrue(finished().signedIn)
        assertEquals(1, exchanges.get())
        assertTrue(fakeStore.credential == credential(1))
    }

    @Test fun activationCodeTravelsWithChooserAssertionOnlyToExchange() = onMain {
        fakeStore.credential = null
        val activation = "0123456789abcdef".repeat(4)
        val adapter = object : HibiAssertionTransport, HibiTransport by transport {
            override fun challenge() = HibiChallenge("fixture-nonce", 1_000)
            override fun exchange(assertion: String, activationCode: String?): HibiTokens {
                check(assertion == "fixture-assertion" && activationCode == activation)
                return rotated(1)
            }
        }
        val auth = HibiAuth(null, adapter, now::get, fakeStore, enabled = true, revocable = true)
        auth.startAssertionSignIn(adapter, now::get, activation) { nonce ->
            check(nonce == "fixture-nonce")
            "fixture-assertion"
        }
        while (auth.view.busy) delay(10)
        assertTrue(auth.view.signedIn)
        assertTrue(fakeStore.credential == credential(1))
    }

    @Test fun signOutRevokesLateSignInWithoutPublishingOrSavingIt() = onMain {
        fakeStore.credential = null
        val auth = HibiAuth(null, transport, now::get, fakeStore, enabled = true, revocable = true)
        val reply = Gate()
        auth.startSignIn(assertion = { "synthetic-assertion" }, exchange = {
            assertEquals("synthetic-assertion", it)
            reply.stop()
            rotated(1)
        })
        try {
            reply.entered.await()
            auth.signOut()
            fakeStore.cleared.await()
        } finally {
            reply.release()
        }
        assertTrue(transport.revoked.await() == credential(1))
        assertTrue(fakeStore.credential == null)
        assertFalse(auth.view.signedIn)
        assertEquals(0, transport.requests.get())
    }

    @Test fun keystoreRecordIsEncryptedBoundAndHasNoRecoverableOldTokenAfterMarking() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "hibi-session-test-${UUID.randomUUID()}"
        val store = KeystoreHibiRefreshStore(context, config, name)
        val record = File(context.noBackupFilesDir, name)
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        try {
            val fake = credential(0)
            store.save(fake)
            assertTrue(!String(record.readBytes(), Charsets.ISO_8859_1).contains(fake))
            assertTrue(store.read() == fake)
            assertTrue(keyStore.getKey(name, null).encoded == null)
            val reconfigured = KeystoreHibiRefreshStore(context, config.copy(api = "https://other.example.test"), name)
            assertTrue(runCatching { reconfigured.read() }.isFailure)
            store.markUnresolved()
            assertTrue(runCatching { store.read() }.exceptionOrNull() is HibiSavedRotationUnresolved)
            store.save(credential(1))
            assertTrue(KeystoreHibiRefreshStore(context, config, name).read() == credential(1))
            keyStore.deleteEntry(name)
            assertTrue(runCatching { store.read() }.isFailure)
        } finally {
            store.clear()
            keyStore.deleteEntry(name)
        }
        assertTrue(store.read() == null)
    }

    @Test fun checksCapabilityAndRequiresValidReplacement() {
        val discovery = JSONObject().put("issuer", config.issuer)
        assertFalse(supportsHibiRefresh(discovery, config.issuer))
        discovery.put("grant_types_supported", JSONArray().put("authorization_code").put("refresh_token"))
        assertFalse(supportsHibiRefresh(discovery, config.issuer))
        discovery.put("scopes_supported", JSONArray().put("offline_access"))
        assertTrue(supportsHibiRefresh(discovery, config.issuer))
        assertTrue(runCatching { supportsHibiRefresh(discovery, "https://other.example.test") }.isFailure)
        val response = JSONObject().put("access_token", access(1)).put("token_type", "Bearer")
            .put("expires_in", 1).put("scope", "openid hibi.time.read")
        assertTrue(parseHibiTokens(response, offlineRequested = false).refresh == null)
        assertTrue(runCatching { parseHibiTokens(response, offlineRequested = true, rotating = true) }.isFailure)
        response.put("scope", "openid hibi.time.read offline_access").put("refresh_token", credential(1))
        assertTrue(parseHibiTokens(response, offlineRequested = true).refresh == credential(1))
        assertTrue(parseHibiTokens(response, offlineRequested = true, rotating = true).refresh == credential(1))
        assertTrue(runCatching { parseHibiTokens(response, offlineRequested = false) }.isFailure)
    }

    @Test fun expiredSpacesReadAndAccountBootstrapShareOneRenewal() = onMain {
        val auth = owner()
        restore(auth)
        val spaces = checkNotNull(auth.spaces)
        val rotation = Gate()
        now.addAndGet(1_000)
        transport.renew = { rotation.stop(); rotated(it) }
        val requests = AtomicInteger()
        transport.apiCall = { access, call ->
            requests.incrementAndGet()
            check(access == access(2))
            emptySpacesApi(call)
        }
        coroutineScope {
            val memberships = async { auth.listSpaces() }
            rotation.entered.await()
            try {
                spaces.refreshMemberships()
                assertEquals(0, requests.get())
                assertEquals(2, transport.renewals.get())
            } finally {
                rotation.release()
            }
            assertEquals(0, memberships.await().length())
            awaitMemberships(spaces)
            assertEquals(ACCOUNT, spaces.view.accountId)
            assertEquals(emptyList<HibiSpace>(), spaces.view.memberships)
            assertEquals(3, requests.get()) // Direct read, account bootstrap and listing all use the replacement.
            assertEquals(2, transport.renewals.get())
        }
    }

    @Test fun spaceWriteRetriesPreMutation401ButNotDenialOrAmbiguousFailure() = onMain {
        val auth = owner()
        restore(auth)
        val spaces = checkNotNull(auth.spaces)
        spaces.refreshMemberships()
        awaitMemberships(spaces) { spaces.view.memberships != null }
        val calls = AtomicInteger()
        transport.apiCall = { access, call ->
            check(call.method == "POST" && call.path == "/api/v1/spaces" && call.success == 201)
            when (call.body?.getString("name")) {
                "Denied" -> {
                    calls.incrementAndGet()
                    throw HibiApiFailure(hibiApiError(409, "space_name_conflict"))
                }
                "Retry" -> if (calls.incrementAndGet() == 2) {
                    check(access == access(1))
                    throw HibiUnauthorized()
                } else {
                    check(access == access(2))
                    spaceResponse(SPACE_A, "Retry")
                }
                "Ambiguous" -> {
                    calls.incrementAndGet() // The server could have committed before the connection failed.
                    throw IOException()
                }
                else -> error("Unexpected operation")
            }
        }
        spaces.create("Denied")
        awaitMemberships(spaces) { calls.get() >= 1 }
        assertEquals(HibiMessage("spaces.error.name_conflict"), spaces.view.membershipMessage)
        assertEquals(1, calls.get())
        assertEquals(1, transport.renewals.get())

        spaces.create("Retry")
        awaitMemberships(spaces) { calls.get() >= 3 }
        assertEquals(listOf(HibiSpace(SPACE_A, "Retry")), spaces.view.memberships)
        assertEquals(3, calls.get())
        assertEquals(2, transport.renewals.get())

        spaces.create("Ambiguous")
        awaitMemberships(spaces) { calls.get() >= 4 }
        assertEquals(HibiMessage("common.error.change_unconfirmed"), spaces.view.membershipMessage)
        assertEquals(4, calls.get())
        assertEquals(2, transport.renewals.get())
        assertTrue(auth.view.signedIn)
    }

    @Test fun signOutClearsSpacesBeforeLateMembershipReply() = onMain {
        val auth = owner()
        restore(auth)
        val spaces = checkNotNull(auth.spaces)
        val reply = Gate()
        val returned = CompletableDeferred<Unit>()
        transport.apiCall = { _, call ->
            if (call.path == "/api/v1/spaces") {
                reply.stop()
                returned.complete(Unit)
                JSONObject().put("spaces", JSONArray().put(spaceResponse(SPACE_A, "Garden")))
            } else emptySpacesApi(call)
        }
        spaces.refreshMemberships()
        reply.entered.await()
        try {
            assertEquals(ACCOUNT, spaces.view.accountId)
            auth.signOut()
            assertEquals(HibiSpacesView(), spaces.view)
            assertTrue(auth.spaces == null)
        } finally {
            reply.release()
        }
        returned.await()
        fakeStore.cleared.await()
        yield()
        assertEquals(HibiSpacesView(), spaces.view)
        assertFalse(auth.view.signedIn)
    }

    @Test fun lateInvitationCannotPopulateAnotherSelectionOrClosedSession() = onMain {
        val firstReply = CompletableDeferred<JSONObject>()
        val secondReply = CompletableDeferred<JSONObject>()
        val issuedRequests = AtomicInteger()
        val spaces = HibiSpaces(Dispatchers.Main.immediate) { call ->
            when (call.path) {
                "/api/v1/account" -> JSONObject().put("account_id", ACCOUNT)
                "/api/v1/spaces" -> JSONObject().put("spaces", JSONArray()
                    .put(spaceResponse(SPACE_A, "Garden")).put(spaceResponse(SPACE_B, "Garden")))
                "/api/v1/spaces/$SPACE_A" -> spaceResponse(SPACE_A, "Garden")
                "/api/v1/spaces/$SPACE_B" -> spaceResponse(SPACE_B, "Garden")
                "/api/v1/spaces/$SPACE_A/invitations" -> if (call.method == "POST") {
                    if (issuedRequests.incrementAndGet() == 1) firstReply.await() else secondReply.await()
                } else JSONObject().put("invitations", JSONArray())
                "/api/v1/spaces/$SPACE_B/invitations" -> JSONObject().put("invitations", JSONArray())
                else -> error("Unexpected endpoint")
            }
        }
        spaces.refreshMemberships()
        awaitMemberships(spaces)
        spaces.select(SPACE_A)
        while (spaces.view.spaceBusy) delay(10)
        spaces.issue(SPACE_A)
        while (issuedRequests.get() != 1) delay(10)
        spaces.select(SPACE_B)
        firstReply.complete(issuedResponse())
        while (spaces.view.spaceBusy) delay(10)
        yield()
        assertEquals(SPACE_B, spaces.view.activeId)
        assertEquals(emptyList<HibiInvitation>(), spaces.view.invitations)
        assertTrue(spaces.view.issued == null)

        spaces.select(SPACE_A)
        while (spaces.view.spaceBusy) delay(10)
        spaces.issue(SPACE_A)
        while (issuedRequests.get() != 2) delay(10)
        spaces.close()
        secondReply.complete(issuedResponse())
        yield()
        assertEquals(HibiSpacesView(), spaces.view)
    }

    private suspend fun awaitMemberships(spaces: HibiSpaces, started: () -> Boolean = { true }) {
        while (!started() || spaces.view.membershipBusy) delay(10)
    }

    private suspend fun expectFailure(key: String, action: suspend () -> Unit) {
        val error = runCatching { action() }.exceptionOrNull() as? HibiSessionFailure
        assertEquals(HibiMessage(key), error?.uiMessage)
    }

    private class Gate {
        val entered = CompletableDeferred<Unit>()
        private val release = CountDownLatch(1)
        fun stop() {
            entered.complete(Unit)
            check(release.await(10, TimeUnit.SECONDS))
        }
        fun release() = release.countDown()
    }

    private class MemoryStore : HibiRefreshStore {
        @Volatile var credential: String? = credential(0)
        @Volatile var unresolved = false
        @Volatile var beforeSave: () -> Unit = {}
        val cleared = CompletableDeferred<Unit>()

        fun snapshot() = MemoryStore().also {
            it.credential = credential
            it.unresolved = unresolved
        }

        override fun read(): String? = if (unresolved) throw HibiSavedRotationUnresolved() else credential
        override fun save(credential: String) {
            beforeSave()
            this.credential = credential
            unresolved = false
        }
        override fun markUnresolved() {
            credential = null
            unresolved = true
        }
        override fun clear() {
            credential = null
            unresolved = false
            cleared.complete(Unit)
        }
    }

    private class TestTransport : HibiTransport {
        val revoked = CompletableDeferred<String>()
        override fun revoke(credential: String) { check(revoked.complete(credential)) }

        val renewals = AtomicInteger()
        val requests = AtomicInteger()
        @Volatile var renew: (Int) -> HibiTokens = ::rotated
        @Volatile var apiCall: (String, HibiApiRequest) -> JSONObject = { _, call -> emptySpacesApi(call) }
        @Volatile private var expected = credential(0)

        override fun supportsOfflineAccess() = true
        override fun exchange(code: String, pending: PendingSignIn): HibiTokens = error("Unexpected browser exchange")
        override fun refresh(credential: String): HibiTokens {
            val step = renewals.incrementAndGet()
            check(credential == expected)
            return renew(step).also { expected = checkNotNull(it.refresh) }
        }
        override fun api(access: String, call: HibiApiRequest): JSONObject {
            requests.incrementAndGet()
            return apiCall(access, call)
        }
    }

    private companion object {
        const val ACCOUNT = "00000000-0000-0000-0000-000000000001"
        const val SPACE_A = "10000000-0000-0000-0000-000000000001"
        const val SPACE_B = "10000000-0000-0000-0000-000000000002"
        fun spaceResponse(id: String, name: String) = JSONObject().put("id", id).put("name", name)
        fun issuedResponse() = JSONObject().put("id", "20000000-0000-0000-0000-000000000001")
            .put("expires_at", "2025-01-02T03:04:05Z").put("code", "synthetic-share-code")
        fun emptySpacesApi(call: HibiApiRequest) = when (call.path) {
            "/api/v1/account" -> JSONObject().put("account_id", ACCOUNT)
            "/api/v1/spaces" -> JSONObject().put("spaces", JSONArray())
            else -> error("Unexpected operation")
        }
        fun access(step: Int) = "synthetic-access-$step"
        fun credential(step: Int) = "synthetic-refresh-$step"
        fun rotated(step: Int) = HibiTokens(access(step), 1_000, credential(step))
    }
}
