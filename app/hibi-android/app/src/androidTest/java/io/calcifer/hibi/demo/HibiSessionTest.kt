package io.calcifer.hibi.demo

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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

    private suspend fun restore(auth: HibiAuth) {
        auth.foreground()
        assertEquals(UTC, auth.loadProtectedTime())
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
            val first = async { auth.loadProtectedTime() }
            response.entered.await()
            val second = async(start = CoroutineStart.UNDISPATCHED) { auth.loadProtectedTime() }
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
            assertEquals(UTC, first.await())
            assertEquals(UTC, second.await())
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
        transport.readTime = { token ->
            if (token == access(1)) {
                stale.stop()
                throw HibiUnauthorized()
            }
            UTC
        }
        coroutineScope {
            val older = async { auth.loadProtectedTime() }
            stale.entered.await()
            try {
                now.addAndGet(1_000)
                assertEquals(UTC, auth.loadProtectedTime())
            } finally {
                stale.release()
            }
            assertEquals(UTC, older.await())
        }
        assertEquals(2, transport.renewals.get())
        transport.readTime = { throw HibiForbidden() }
        expectFailure("Access denied") { auth.loadProtectedTime() }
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
                expectFailure("Could not confirm session renewal. Sign in again.") { auth.loadProtectedTime() }
            }
            reply.entered.await()
            try {
                // A new owner sees only the durable state at the point the process would die.
                val snapshot = fakeStore.snapshot()
                val restartedTransport = TestTransport()
                val restarted = HibiAuth(config, restartedTransport, now::get, snapshot, worker = Dispatchers.Unconfined)
                restarted.foreground()
                assertFalse(restarted.view.signedIn)
                assertEquals("Could not confirm session renewal. Sign in again.", restarted.view.message)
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
        expectFailure("Network unavailable. Try again.") { auth.loadProtectedTime() }
        assertTrue(fakeStore.credential == credential(0))
        assertTrue(auth.view.signedIn)
        transport.renew = { throw HibiRefreshRejected() }
        expectFailure("Session denied. Sign in again.") { auth.loadProtectedTime() }
        expectFailure("Session expired. Sign in again.") { auth.loadProtectedTime() }
        assertEquals(2, transport.renewals.get())
        assertEquals(0, transport.requests.get())
        assertFalse(auth.view.signedIn)
    }

    @Test fun aFailedReplacementNeverReleasesAccess() = onMain {
        fakeStore.beforeSave = { throw IOException() }
        val auth = owner()
        auth.foreground()
        expectFailure("Could not confirm session renewal. Sign in again.") { auth.loadProtectedTime() }
        assertEquals(0, transport.requests.get())
        assertFalse(auth.view.signedIn)
    }

    @Test fun signOutCannotBeUndoneByLateRotation() = onMain {
        val auth = owner()
        val reply = Gate()
        transport.renew = { step -> reply.stop(); rotated(step) }
        coroutineScope {
            auth.foreground()
            val call = async(start = CoroutineStart.UNDISPATCHED) {
                expectFailure("Session expired. Sign in again.") { auth.loadProtectedTime() }
            }
            reply.entered.await()
            try {
                auth.signOut()
                fakeStore.cleared.await()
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

    private suspend fun expectFailure(message: String, action: suspend () -> String) {
        val error = runCatching { action() }.exceptionOrNull() as? HibiSessionFailure
        assertEquals(message, error?.message)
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
        val renewals = AtomicInteger()
        val requests = AtomicInteger()
        @Volatile var renew: (Int) -> HibiTokens = ::rotated
        @Volatile var readTime: (String) -> String = { UTC }
        @Volatile private var expected = credential(0)

        override fun supportsOfflineAccess() = true
        override fun exchange(code: String, pending: PendingSignIn): HibiTokens = error("Unexpected browser exchange")
        override fun refresh(credential: String): HibiTokens {
            val step = renewals.incrementAndGet()
            check(credential == expected)
            return renew(step).also { expected = checkNotNull(it.refresh) }
        }
        override fun time(access: String): String {
            requests.incrementAndGet()
            return readTime(access)
        }
    }

    private companion object {
        const val UTC = "2025-01-02T03:04:05Z"
        fun access(step: Int) = "synthetic-access-$step"
        fun credential(step: Int) = "synthetic-refresh-$step"
        fun rotated(step: Int) = HibiTokens(access(step), 1_000, credential(step))
    }
}
