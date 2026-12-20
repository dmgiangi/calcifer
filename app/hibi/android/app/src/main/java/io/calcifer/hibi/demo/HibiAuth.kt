package io.calcifer.hibi.demo

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID

internal const val HIBI_CLIENT = "hibi-android"
// The issuer and API still use this scope for access to spaces.
private const val BASE_SCOPE = "openid hibi.time.read"
private const val OFFLINE = "offline_access"
private const val FLOW_MS = 300_000L
private val random = SecureRandom()
private val encoder = Base64.getUrlEncoder().withoutPadding()
private fun randomParameter() = encoder.encodeToString(ByteArray(32).also(random::nextBytes))

internal data class HibiEndpoints(val issuer: String, val api: String, val callback: String) {
    val configured = issuer.startsWith("https://") && api.startsWith("https://") && callback.isNotEmpty()
}

internal class PendingSignIn(val deadline: Long, val offline: Boolean) {
    val state = randomParameter()
    val nonce = randomParameter()
    val verifier = randomParameter()
    val challenge = encoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
}

internal class HibiTokens(val access: String, val lifetimeMs: Long, val refresh: String? = null)

internal interface HibiTransport {
    fun supportsOfflineAccess(): Boolean = error("Browser sign-in is not available")
    fun exchange(code: String, pending: PendingSignIn): HibiTokens = error("Browser sign-in is not available")
    fun refresh(credential: String): HibiTokens
    fun api(access: String, call: HibiApiRequest): JSONObject
    fun revoke(credential: String) = Unit
}
internal class HibiUnauthorized : Exception()
internal class HibiForbidden : Exception()
internal class HibiRefreshNotSent : Exception()
internal class HibiRefreshRejected : Exception()

internal enum class HibiDeletionState { Pending, NotSent, Unknown }

internal data class HibiView(
    val signedIn: Boolean = false,
    val pending: Boolean = false,
    val busy: Boolean = false,
    val restoring: Boolean = false,
    val clearing: Boolean = false,
    val message: HibiMessage? = null,
    val deletion: HibiDeletionState? = null,
)

private val EXPIRED = HibiMessage("auth.error.expired")
private val DENIED = HibiMessage("auth.error.denied")
internal val HibiNetworkUnavailable = HibiMessage("auth.error.network")
internal val HibiAccessExpired = HibiMessage("auth.error.access_expired")
private val UNRESOLVED = HibiMessage("auth.error.renewal")
private val STORAGE = HibiMessage("auth.error.storage")

// Only app-owned messages can reach the UI, not transport or parser exceptions.
internal class HibiSessionFailure(val uiMessage: HibiMessage) : Exception(uiMessage.key)

internal class HibiAuth(
    private val config: HibiEndpoints?,
    private val transport: HibiTransport,
    private val clock: () -> Long,
    private val store: HibiRefreshStore? = null,
    private val main: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val worker: CoroutineDispatcher = Dispatchers.IO,
    val enabled: Boolean = config?.configured == true,
    private val revocable: Boolean = false,
    val canDeleteAccount: Boolean = false,
) {
    var view by mutableStateOf(HibiView())
        private set
    // Owned by the main dispatcher. The store lock also orders disk operations across sessions.
    private val scope = CoroutineScope(SupervisorJob() + main)
    private val storage = Mutex()
    private var restoreStarted = false
    private var restoring: Deferred<Unit>? = null
    private var pending: PendingSignIn? = null
    val waitingForBrowser get() = pending != null
    private class Access(val token: String, val expiry: Long)
    private class Session(var refresh: String?, var access: Access? = null) {
        var renewal: Deferred<Access>? = null
    }
    private var session: Session? = null
    var spaces by mutableStateOf<HibiSpaces?>(null)
        private set
    private var generation = 0L

    private fun openSession(active: Session) {
        session = active
        spaces = HibiSpaces(main) { call ->
            requestApi(active, call)
        }
    }

    fun foreground() {
        expire()
        if (!enabled || restoreStarted || store == null) return
        restoreStarted = true
        val attempt = generation
        view = HibiView(busy = true, restoring = true)
        val operation = scope.async(start = CoroutineStart.LAZY) {
            try {
                val credential = try {
                    saved(attempt) { read() }
                } catch (_: HibiSavedRotationUnresolved) {
                    fail(attempt, UNRESOLVED)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    fail(attempt, STORAGE)
                }
                checkAttempt(attempt)
                if (credential != null) {
                    val active = Session(credential)
                    openSession(active)
                    try {
                        access(active)
                    } catch (e: HibiSessionFailure) {
                        if (attempt == generation) view = HibiView(signedIn = true, message = e.uiMessage)
                        throw e
                    }
                }
                view = HibiView(signedIn = credential != null)
            } finally {
                if (attempt == generation) restoring = null
            }
        }
        restoring = operation
        operation.start()
    }

    fun startBrowser(open: (Uri) -> Unit) {
        val config = config ?: return
        if (!enabled || view.signedIn || view.busy || view.pending) return
        restoreStarted = true
        val attempt = ++generation
        view = HibiView(pending = true)
        scope.launch {
            val offline = try {
                withContext(worker) { transport.supportsOfflineAccess() }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (attempt == generation) reset(HibiNetworkUnavailable)
                return@launch
            }
            if (attempt != generation) return@launch
            val flow = PendingSignIn(clock() + FLOW_MS, offline)
            pending = flow
            scope.launch {
                delay(FLOW_MS)
                if (pending === flow) cancelBrowser()
            }
            val url = Uri.parse("${config.issuer}/oauth2/authorize").buildUpon()
                .appendQueryParameter("response_type", "code")
                .appendQueryParameter("client_id", HIBI_CLIENT)
                .appendQueryParameter("redirect_uri", config.callback)
                .appendQueryParameter("scope", if (offline) "$BASE_SCOPE $OFFLINE" else BASE_SCOPE)
                .apply { if (offline) appendQueryParameter("prompt", "consent") }
                .appendQueryParameter("state", flow.state)
                .appendQueryParameter("nonce", flow.nonce)
                .appendQueryParameter("code_challenge", flow.challenge)
                .appendQueryParameter("code_challenge_method", "S256").build()
            try { open(url) } catch (_: android.content.ActivityNotFoundException) {
                reset(HibiMessage("auth.error.no_browser"))
            }
        }
    }

    fun cancelBrowser() {
        if (view.pending) reset(HibiMessage("auth.error.canceled"))
    }

    fun callback(uri: Uri?): Boolean {
        val flow = pending ?: return false
        pending = null
        val code = uri?.takeIf {
            clock() < flow.deadline && it.fragment == null && it.isHierarchical &&
                it.toString().substringBefore('?') == config?.callback &&
                it.getQueryParameters("state").singleOrNull() == flow.state
        }?.let { valid ->
            val errors = valid.getQueryParameters("error")
            val codes = valid.getQueryParameters("code")
            if (errors.isEmpty()) codes.singleOrNull()?.takeIf { it.isNotBlank() }
            else {
                if (errors.singleOrNull() == "access_denied" && codes.isEmpty()) {
                    reset(HibiMessage("auth.error.access_denied"))
                    return true
                }
                null
            }
        }
        if (code == null) {
            reset(HibiMessage("auth.error.invalid_response"))
            return true
        }
        val attempt = ++generation
        val started = clock()
        view = HibiView(busy = true)
        scope.launch {
            val result = try {
                withContext(worker) { transport.exchange(code, flow) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (attempt == generation) reset(HibiMessage("auth.error.sign_in_failed"))
                return@launch
            }
            acceptSignIn(attempt, started, result)
        }
        return true
    }

    fun startSignIn(assertion: suspend (isCurrent: () -> Boolean) -> String, exchange: (String) -> HibiTokens) {
        if (!enabled || view.signedIn || view.busy || view.pending) return
        restoreStarted = true
        val attempt = ++generation
        view = HibiView(busy = true)
        scope.launch {
            val idToken = try {
                assertion { attempt == generation }
            } catch (e: Exception) {
                finishSignInFailure(attempt, e)
                return@launch
            }
            if (attempt != generation) return@launch
            val started = clock()
            val result = try {
                withContext(worker) { exchange(idToken) }
            } catch (e: Exception) {
                finishSignInFailure(attempt, e)
                return@launch
            }
            acceptSignIn(attempt, started, result)
        }
    }

    private fun finishSignInFailure(attempt: Long, failure: Exception) {
        if (failure is CancellationException) throw failure
        if (attempt == generation) reset((failure as? HibiSessionFailure)?.uiMessage
            ?: HibiMessage("auth.error.sign_in_failed"))
    }

    private suspend fun acceptSignIn(attempt: Long, started: Long, result: HibiTokens) {
        if (attempt != generation) {
            revoke(result.refresh)
            return
        }
        val activeAccess = Access(result.access, started + result.lifetimeMs)
        if (activeAccess.expiry <= clock()) {
            reset(HibiMessage("auth.error.sign_in_failed"))
            revoke(result.refresh)
            return
        }
        if (result.refresh != null) {
            try {
                saved(attempt) { save(result.refresh) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (attempt == generation) reset(STORAGE, clear = true)
                revoke(result.refresh)
                return
            }
        }
        if (attempt != generation) {
            revoke(result.refresh)
            return
        }
        val active = Session(result.refresh, activeAccess)
        openSession(active)
        view = HibiView(signedIn = true)
        if (result.refresh == null) {
            delay((activeAccess.expiry - clock()).coerceAtLeast(0))
            if (session === active) expire()
        }
    }

    private fun expire() {
        val active = session ?: return
        if (active.refresh == null && active.access?.let { clock() >= it.expiry } == true) reset(EXPIRED)
    }

    internal suspend fun requestApi(call: HibiApiRequest): JSONObject = withContext(main) {
        restoring?.await()
        val active = session ?: throw HibiSessionFailure(EXPIRED)
        requestApi(active, call)
    }

    private suspend fun requestApi(active: Session, call: HibiApiRequest): JSONObject {
        if (view.deletion == HibiDeletionState.Pending) throw HibiSessionFailure(call.failureMessage)
        suspend fun request(access: Access): JSONObject = try {
            checkActive(active)
            withContext(worker) { transport.api(access.token, call) }.also { checkActive(active) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            checkActive(active)
            if (e is HibiUnauthorized || e is HibiApiFailure || e is HibiSessionFailure) throw e
            throw HibiSessionFailure(if (e is HibiForbidden) HibiMessage("auth.error.access_denied") else call.failureMessage)
        }

        val first = access(active)
        try {
            return request(first)
        } catch (_: HibiUnauthorized) {
            // Only a pre-mutation 401 permits one retry. Never replay a write after an ambiguous failure.
            if (view.deletion == HibiDeletionState.Pending) throw HibiSessionFailure(DENIED)
            val retry = access(active, rejected = first)
            try {
                return request(retry)
            } catch (_: HibiUnauthorized) {
                if (session === active && active.access === retry && active.renewal == null &&
                    view.deletion != HibiDeletionState.Pending
                ) {
                    reset(DENIED, clear = active.refresh != null)
                }
                throw HibiSessionFailure(DENIED)
            }
        }
    }

    private suspend fun access(active: Session, rejected: Access? = null): Access {
        checkActive(active)
        // Join an existing rotation before considering access rejected by a different caller.
        val current = active.renewal?.await() ?: active.access?.takeIf { it !== rejected && it.expiry > clock() } ?: run {
            val credential = active.refresh ?: fail(generation, EXPIRED, clear = false)
            val attempt = generation
            val rotation = scope.async(start = CoroutineStart.LAZY) {
                try { rotate(active, attempt, credential) } finally { active.renewal = null }
            }
            active.renewal = rotation
            rotation.start()
            rotation.await()
        }
        checkActive(active)
        if (current.expiry <= clock()) throw HibiSessionFailure(HibiAccessExpired)
        return current
    }

    private suspend fun rotate(active: Session, attempt: Long, credential: String): Access {
        try {
            saved(attempt) { markUnresolved() }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            fail(attempt, STORAGE)
        }
        checkAttempt(attempt)
        active.access = null
        val started = clock()
        val result = try {
            withContext(worker) { transport.refresh(credential) }
        } catch (_: HibiRefreshNotSent) {
            // The transport proves the body never left the phone. Restore the unused credential.
            saveReplacement(attempt, credential)
            throw HibiSessionFailure(HibiNetworkUnavailable)
        } catch (_: HibiRefreshRejected) {
            fail(attempt, DENIED)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            fail(attempt, UNRESOLVED)
        }
        val next = result.refresh?.takeIf { it != credential } ?: fail(attempt, UNRESOLVED)
        saveReplacement(attempt, next)
        active.refresh = next
        return Access(result.access, started + result.lifetimeMs).also { active.access = it }
    }

    private suspend fun saveReplacement(attempt: Long, credential: String) {
        try {
            saved(attempt) { save(credential) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            fail(attempt, UNRESOLVED)
        }
        checkAttempt(attempt)
    }

    fun deleteAccount(onDeleted: (String) -> Unit) {
        val active = session ?: return
        if (!canDeleteAccount || !view.signedIn || view.clearing ||
            view.deletion == HibiDeletionState.Pending || view.deletion == HibiDeletionState.Unknown
        ) return
        val knownAccount = spaces?.view?.accountId
        view = view.copy(deletion = HibiDeletionState.Pending)
        scope.launch {
            var requested = false
            val accountId = try {
                val current = access(active)
                val id = knownAccount ?: withContext(worker) {
                    val account = transport.api(current.token, HibiApiRequest.account()).getString("account_id")
                    UUID.fromString(account).toString()
                }
                checkActive(active)
                requested = true
                withContext(worker) { transport.api(current.token, HibiApiRequest.deleteAccount()) }
                id
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (session === active) {
                    view = view.copy(deletion = if (requested && e !is HibiUnauthorized) {
                        HibiDeletionState.Unknown
                    } else HibiDeletionState.NotSent)
                }
                return@launch
            }
            if (session === active) {
                reset(HibiMessage("account_deletion.completed"), clear = true)
                onDeleted(accountId)
            }
        }
    }

    fun signOut() {
        if (!view.clearing && view.deletion != HibiDeletionState.Pending) {
            reset(null, clear = true, revokeSession = revocable)
        }
    }

    private suspend fun revoke(credential: String?) {
        if (!revocable || credential == null) return
        try {
            withContext(worker) { transport.revoke(credential) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            // Sign-out stays local when the server is unreachable. Never restore or retry the credential.
        }
    }

    private fun checkAttempt(attempt: Long) {
        if (attempt != generation) throw HibiSessionFailure(EXPIRED)
    }

    private fun checkActive(active: Session) {
        if (session !== active) throw HibiSessionFailure(EXPIRED)
    }

    private suspend fun <T> saved(attempt: Long, action: HibiRefreshStore.() -> T): T = storage.withLock {
        checkAttempt(attempt)
        withContext(worker) { requireNotNull(store).action() }
    }

    private fun fail(attempt: Long, message: HibiMessage, clear: Boolean = true): Nothing {
        checkAttempt(attempt)
        reset(message, clear)
        throw HibiSessionFailure(message)
    }

    private fun reset(message: HibiMessage?, clear: Boolean = false, revokeSession: Boolean = false) {
        val attempt = ++generation
        // The server can revoke using the previous credential even if it just rotated.
        val activeRefresh = if (revokeSession) session?.refresh else null
        val readForRevoke = revokeSession && restoring != null && activeRefresh == null
        pending = null
        restoring = null
        session = null
        spaces?.close()
        spaces = null
        if (!clear || store == null) {
            view = HibiView(message = message)
            if (activeRefresh != null) scope.launch { revoke(activeRefresh) }
            return
        }
        // Invalidate immediately, and serialize the wipe behind any already-dispatched write.
        view = HibiView(busy = true, clearing = true, message = message)
        scope.launch {
            var storedRefresh: String? = null
            val cleared = try {
                saved(attempt) {
                    if (readForRevoke) storedRefresh = try { read() } catch (_: Exception) { null }
                    clear()
                }
                true
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                false
            }
            if (attempt == generation) {
                view = HibiView(message = if (cleared) message else HibiMessage("auth.error.clear_session"))
            }
            revoke(activeRefresh ?: storedRefresh)
        }
    }
}

private lateinit var processSession: HibiAuth
internal val HibiSession: HibiAuth get() = processSession

class HibiApplication : android.app.Application() {
    override fun onCreate() {
        super.onCreate()
        processSession = createHibiSession(this)
    }
}
