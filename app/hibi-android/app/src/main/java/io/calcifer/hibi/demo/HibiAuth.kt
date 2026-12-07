package io.calcifer.hibi.demo

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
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
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.math.BigInteger
import java.time.Duration
import java.time.Instant
import java.util.Base64
import javax.net.ssl.HttpsURLConnection

internal const val HIBI_CLIENT = "hibi-android"
private const val BASE_SCOPE = "openid hibi.time.read"
private const val OFFLINE = "offline_access"
private const val REFRESH_GRANT = "refresh_token"
private const val FLOW_MS = 300_000L
private val random = SecureRandom()
private val encoder = Base64.getUrlEncoder().withoutPadding()
private val decoder = Base64.getUrlDecoder()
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
    fun supportsOfflineAccess(): Boolean
    fun exchange(code: String, pending: PendingSignIn): HibiTokens
    fun refresh(credential: String): HibiTokens
    fun time(access: String): String
    fun api(access: String, call: HibiApiRequest): JSONObject = throw UnsupportedOperationException()
}

internal class HibiClient(private val config: HibiEndpoints) : HibiTransport {
    override fun supportsOfflineAccess(): Boolean = try {
        val discovery = json("${config.issuer}/.well-known/openid-configuration")
        supportsHibiRefresh(discovery, config.issuer)
    } catch (e: HibiHttpStatus) {
        if (e.status == 404 || e.status == 410) false else throw e
    }

    override fun exchange(code: String, pending: PendingSignIn): HibiTokens {
        val tokens = tokenRequest(mapOf("grant_type" to "authorization_code", "client_id" to HIBI_CLIENT,
            "code" to code, "redirect_uri" to config.callback, "code_verifier" to pending.verifier))
        val parsed = parseHibiTokens(tokens, offlineRequested = pending.offline)
        val jwks = json("${config.issuer}/oauth2/jwks")
        val now = Instant.now()
        val idExpiry = verifyIdToken(tokens.getString("id_token"), jwks, config.issuer, pending.nonce, now.epochSecond)
        val idLifetimeMs = Duration.between(now, Instant.ofEpochSecond(idExpiry)).toMillis()
        return if (parsed.refresh != null) parsed
        else HibiTokens(parsed.access, minOf(parsed.lifetimeMs, idLifetimeMs))
    }

    override fun refresh(credential: String): HibiTokens {
        val tokens = tokenRequest(mapOf("grant_type" to REFRESH_GRANT, "client_id" to HIBI_CLIENT,
            REFRESH_GRANT to credential), rotating = true)
        return parseHibiTokens(tokens, offlineRequested = true, rotating = true).also {
            require(it.refresh != credential)
        }
    }

    override fun time(access: String): String {
        val value = json("${config.api}/api/v1/time", bearer = access).getString("timestamp")
        require(value.endsWith('Z'))
        Instant.parse(value)
        return value
    }

    override fun api(access: String, call: HibiApiRequest): JSONObject =
        json("${config.api}${call.path}", bearer = access, api = call)

    private fun tokenRequest(fields: Map<String, String>, rotating: Boolean = false): JSONObject {
        val form = fields.entries.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, Charsets.UTF_8)}" }
        return json("${config.issuer}/oauth2/token", form = form, rotating = rotating)
    }

    private fun json(
        url: String,
        form: String? = null,
        bearer: String? = null,
        rotating: Boolean = false,
        api: HibiApiRequest? = null,
    ): JSONObject {
        val request = URI(url).toURL().openConnection() as HttpsURLConnection
        try {
            request.connectTimeout = 8_000
            request.readTimeout = 8_000
            request.useCaches = false
            request.instanceFollowRedirects = false
            request.setRequestProperty("Accept", "application/json")
            if (bearer != null) request.setRequestProperty("Authorization", "Bearer $bearer")
            request.requestMethod = api?.method ?: if (form != null) "POST" else "GET"
            if (request.requestMethod != "GET") {
                val body = (form ?: api?.body?.toString().orEmpty()).toByteArray(Charsets.UTF_8)
                request.doOutput = true
                if (form != null) request.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                else if (api?.body != null) request.setRequestProperty("Content-Type", "application/json")
                // Stream every mutation, including bodyless POST and DELETE, to prevent transparent replays.
                request.setFixedLengthStreamingMode(body.size)
                request.setRequestProperty("Connection", "close")
                if (rotating) {
                    try { request.connect() } catch (_: IOException) {
                        // No refresh credential is in the URL or headers. No body was written yet.
                        throw HibiRefreshNotSent()
                    }
                }
                request.outputStream.use { it.write(body) }
            }
            val status = request.responseCode
            if (bearer != null && status == 401) throw HibiUnauthorized()
            if (bearer != null && status == 403) throw HibiForbidden()
            if (rotating && status in setOf(400, 401, 403)) {
                val error = request.errorStream?.let(::readJson)?.optString("error")
                if (error in setOf("invalid_grant", "invalid_client", "unauthorized_client", "unsupported_grant_type",
                        "invalid_scope", "access_denied")) throw HibiRefreshRejected()
            }
            if (status != (api?.success ?: 200)) {
                if (api != null) {
                    val error = try { request.errorStream?.let(::readJson)?.optString("error") }
                    catch (_: Exception) { null }
                    throw HibiApiFailure(hibiApiError(status, error))
                }
                throw HibiHttpStatus(status)
            }
            return if (status == 204) JSONObject() else readJson(request.inputStream)
        } finally {
            request.disconnect()
        }
    }

    private fun readJson(input: InputStream): JSONObject {
        val bytes = input.use { it.readNBytes(65_537) }
        require(bytes.size <= 65_536)
        return JSONObject(String(bytes, Charsets.UTF_8))
    }
}

internal fun supportsHibiRefresh(discovery: JSONObject, issuer: String): Boolean {
    require(discovery.get("issuer") == issuer)
    fun supports(field: String, value: String): Boolean {
        if (!discovery.has(field)) return false
        val array = discovery.getJSONArray(field)
        return (0 until array.length()).any { array.get(it) == value }
    }
    // The issuer advertises both only when the Hibi registration opts in.
    return supports("grant_types_supported", REFRESH_GRANT) && supports("scopes_supported", OFFLINE)
}

internal fun parseHibiTokens(tokens: JSONObject, offlineRequested: Boolean, rotating: Boolean = false): HibiTokens {
    fun text(name: String) = (tokens.get(name) as? String)?.takeIf { it.isNotBlank() } ?: error("Invalid token response")
    require(text("token_type").equals("Bearer", ignoreCase = true))
    val scopes = text("scope").split(' ').toSet()
    require(scopes.containsAll(BASE_SCOPE.split(' ')) && scopes.all { it in BASE_SCOPE.split(' ') || it == OFFLINE })
    val access = text("access_token").also { require(it.all { ch -> ch in '!'..'~' }) }
    val lifetime = when (val seconds = tokens.get("expires_in")) {
        is Int -> seconds.toLong()
        is Long -> seconds
        else -> error("Invalid token lifetime")
    }.also { require(it in 1..86_400) }
    val refresh = if (tokens.has(REFRESH_GRANT)) text(REFRESH_GRANT) else null
    if (refresh != null) {
        require(offlineRequested && (rotating || OFFLINE in scopes))
        require(usableRefreshCredential(refresh))
    }
    require(refresh != null || (!rotating && OFFLINE !in scopes))
    return HibiTokens(access, lifetime * 1000, refresh)
}

private class HibiHttpStatus(val status: Int) : IOException()
internal class HibiUnauthorized : Exception()
internal class HibiForbidden : Exception()
internal class HibiRefreshNotSent : Exception()
internal class HibiRefreshRejected : Exception()

internal fun verifyIdToken(jwt: String, jwks: JSONObject, issuer: String, nonce: String, now: Long): Long {
    val parts = jwt.split('.')
    require(parts.size == 3 && parts.all { it.isNotEmpty() })
    fun decodePart(index: Int) = JSONObject(String(decoder.decode(parts[index]), Charsets.UTF_8))
    val header = decodePart(0)
    require(header.getString("alg") == "RS256" && header.optString("typ", "JWT") == "JWT")
    val kid = header.getString("kid").also { require(it.isNotEmpty()) }
    val keys = jwks.getJSONArray("keys")
    val jwk = (0 until keys.length()).map(keys::getJSONObject).single { it.optString("kid") == kid }
    require(jwk.getString("kty") == "RSA" && jwk.optString("alg", "RS256") == "RS256")
    require(jwk.optString("use", "sig") == "sig")
    val modulus = BigInteger(1, decoder.decode(jwk.getString("n")))
    require(modulus.bitLength() >= 2048)
    val key = KeyFactory.getInstance("RSA").generatePublic(
        RSAPublicKeySpec(modulus, BigInteger(1, decoder.decode(jwk.getString("e")))),
    )
    val signature = Signature.getInstance("SHA256withRSA")
    signature.initVerify(key)
    signature.update("${parts[0]}.${parts[1]}".toByteArray(Charsets.US_ASCII))
    require(signature.verify(decoder.decode(parts[2])))
    val claims = decodePart(1)
    val audience = claims.get("aud")
    require(audience == HIBI_CLIENT || (audience is JSONArray && audience.length() == 1 && audience.getString(0) == HIBI_CLIENT))
    require(claims.getString("iss") == issuer && claims.optString("azp", HIBI_CLIENT) == HIBI_CLIENT)
    require(claims.getString("nonce") == nonce && claims.getString("sub").isNotBlank())
    // The phone's wall clock may lag the issuer. Tolerate small issuance
    // skew, but do not extend expiration or accept a future not-before time.
    require(claims.getLong("iat") <= now + 30 && claims.optLong("nbf", now) <= now)
    return claims.getLong("exp").also { require(it > now) }
}

internal data class HibiView(
    val signedIn: Boolean = false,
    val pending: Boolean = false,
    val busy: Boolean = false,
    val restoring: Boolean = false,
    val clearing: Boolean = false,
    val timestamp: String? = null,
    val message: String? = null,
)

private const val EXPIRED = "Session expired. Sign in again."
private const val DENIED = "Session denied. Sign in again."
private const val UNAVAILABLE = "Network unavailable. Try again."
private const val UNRESOLVED = "Could not confirm session renewal. Sign in again."
private const val STORAGE = "Saved session unavailable. Sign in again."

// Messages may reach the UI or instrumentation; exclude transport and parser exceptions.
internal class HibiSessionFailure(message: String) : Exception(message)

internal class HibiAuth(
    private val config: HibiEndpoints,
    private val transport: HibiTransport,
    private val clock: () -> Long,
    private val store: HibiRefreshStore? = null,
    private val main: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val worker: CoroutineDispatcher = Dispatchers.IO,
) {
    val enabled = config.configured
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
            protectedRequest(active, call.failureMessage) { transport.api(it, call) }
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
                        if (attempt == generation) view = HibiView(signedIn = true, message = e.message)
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
        if (!enabled || view.signedIn || view.busy || view.pending) return
        restoreStarted = true
        val attempt = ++generation
        view = HibiView(pending = true)
        scope.launch {
            val offline = try {
                withContext(worker) { transport.supportsOfflineAccess() }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (attempt == generation) reset(UNAVAILABLE)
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
                reset("No browser available")
            }
        }
    }

    fun cancelBrowser() {
        if (view.pending) reset("Sign-in canceled")
    }

    fun callback(uri: Uri?): Boolean {
        val flow = pending ?: return false
        pending = null
        val code = uri?.takeIf {
            clock() < flow.deadline && it.fragment == null && it.isHierarchical &&
                it.toString().substringBefore('?') == config.callback &&
                it.getQueryParameters("state").singleOrNull() == flow.state
        }?.let { valid ->
            val errors = valid.getQueryParameters("error")
            val codes = valid.getQueryParameters("code")
            if (errors.isEmpty()) codes.singleOrNull()?.takeIf { it.isNotBlank() }
            else {
                if (errors.singleOrNull() == "access_denied" && codes.isEmpty()) {
                    reset("Access denied")
                    return true
                }
                null
            }
        }
        if (code == null) {
            reset("Invalid sign-in response")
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
                if (attempt == generation) reset("Sign-in failed")
                return@launch
            }
            if (attempt != generation) return@launch
            val activeAccess = Access(result.access, started + result.lifetimeMs)
            if (activeAccess.expiry <= clock()) {
                reset("Sign-in failed")
                return@launch
            }
            if (result.refresh != null) {
                try {
                    saved(attempt) { save(result.refresh) }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    if (attempt == generation) reset(STORAGE, clear = true)
                    return@launch
                }
            }
            if (attempt != generation) return@launch
            val active = Session(result.refresh, activeAccess)
            openSession(active)
            view = HibiView(signedIn = true)
            if (result.refresh == null) {
                delay((activeAccess.expiry - clock()).coerceAtLeast(0))
                if (session === active) expire()
            }
        }
        return true
    }

    private fun expire() {
        val active = session ?: return
        if (active.refresh == null && active.access?.let { clock() >= it.expiry } == true) reset(EXPIRED)
    }

    fun loadTime() {
        if (view.busy || !view.signedIn) return
        val attempt = generation
        view = HibiView(signedIn = true, busy = true)
        scope.launch {
            try {
                val timestamp = loadProtectedTime()
                if (attempt == generation) view = HibiView(signedIn = true, timestamp = timestamp)
            } catch (e: HibiSessionFailure) {
                if (attempt == generation) view = HibiView(signedIn = true, message = e.message)
            }
        }
    }

    /** Production protected request path, independent of the screen's single-button busy state. */
    internal suspend fun loadProtectedTime(): String = withContext(main) {
        restoring?.await()
        val active = session ?: throw HibiSessionFailure(EXPIRED)
        protectedRequest(active, "Server time unavailable", transport::time)
    }

    private suspend fun <T> protectedRequest(active: Session, unavailable: String, send: (String) -> T): T {
        suspend fun request(access: Access): T = try {
            checkActive(active)
            withContext(worker) { send(access.token) }.also { checkActive(active) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            checkActive(active)
            if (e is HibiUnauthorized || e is HibiApiFailure || e is HibiSessionFailure) throw e
            throw HibiSessionFailure(if (e is HibiForbidden) "Access denied" else unavailable)
        }

        val first = access(active)
        try {
            return request(first)
        } catch (_: HibiUnauthorized) {
            // Only a pre-mutation 401 permits one retry. Never replay a write after an ambiguous failure.
            val retry = access(active, rejected = first)
            try {
                return request(retry)
            } catch (_: HibiUnauthorized) {
                if (session === active && active.access === retry && active.renewal == null) {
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
        if (current.expiry <= clock()) throw HibiSessionFailure("Session access expired. Try again.")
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
            // The transport proves the form body never left the phone. Restore the unused credential.
            saveReplacement(attempt, credential)
            throw HibiSessionFailure(UNAVAILABLE)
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

    fun signOut() = reset(null, clear = true)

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

    private fun fail(attempt: Long, message: String, clear: Boolean = true): Nothing {
        checkAttempt(attempt)
        reset(message, clear)
        throw HibiSessionFailure(message)
    }

    private fun reset(message: String?, clear: Boolean = false) {
        val attempt = ++generation
        pending = null
        restoring = null
        session = null
        spaces?.close()
        spaces = null
        if (!clear || store == null) {
            view = HibiView(message = message)
            return
        }
        // Invalidate immediately, and serialize the wipe behind any already-dispatched write.
        view = HibiView(busy = true, clearing = true, message = message)
        scope.launch {
            val cleared = try {
                saved(attempt) { clear() }
                true
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                false
            }
            if (attempt == generation) view = HibiView(message = if (cleared) message else "Could not clear saved session")
        }
    }
}

private lateinit var processSession: HibiAuth
internal val HibiSession: HibiAuth get() = processSession

class HibiApplication : android.app.Application() {
    override fun onCreate() {
        super.onCreate()
        val config = HibiEndpoints(BuildConfig.HIBI_ISSUER, BuildConfig.HIBI_API, BuildConfig.HIBI_CALLBACK)
        val store = if (config.configured) KeystoreHibiRefreshStore(this, config) else null
        processSession = HibiAuth(config, HibiClient(config), SystemClock::elapsedRealtime, store)
    }
}

class HibiCallbackActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action == Intent.ACTION_VIEW && HibiSession.callback(intent.data)) {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
        finish()
    }
}
