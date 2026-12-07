package io.calcifer.hibi.demo

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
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
import kotlin.concurrent.thread

private const val CLIENT = "hibi-android"
private const val SCOPE = "hibi.time.read"
private const val FLOW_MS = 300_000L
private val random = SecureRandom()
private val encoder = Base64.getUrlEncoder().withoutPadding()
private val decoder = Base64.getUrlDecoder()
private fun randomParameter() = encoder.encodeToString(ByteArray(32).also(random::nextBytes))

internal data class HibiEndpoints(val issuer: String, val api: String, val callback: String) {
    val configured = issuer.startsWith("https://") && api.startsWith("https://") && callback.isNotEmpty()
}

internal class PendingSignIn(val deadline: Long) {
    val state = randomParameter()
    val nonce = randomParameter()
    val verifier = randomParameter()
    val challenge = encoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
}

internal class HibiTokens(val access: String, val lifetimeMs: Long)

internal interface HibiTransport {
    fun exchange(code: String, pending: PendingSignIn): HibiTokens
    fun time(access: String): String
}

internal class HibiClient(private val config: HibiEndpoints) : HibiTransport {
    override fun exchange(code: String, pending: PendingSignIn): HibiTokens {
        val form = mapOf("grant_type" to "authorization_code", "client_id" to CLIENT,
            "code" to code, "redirect_uri" to config.callback, "code_verifier" to pending.verifier)
            .entries.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, Charsets.UTF_8)}" }
        val tokens = json("${config.issuer}/oauth2/token", form = form)
        require(tokens.getString("token_type").equals("Bearer", ignoreCase = true))
        require(tokens.getString("scope").split(' ').containsAll(listOf("openid", SCOPE)))
        val access = tokens.getString("access_token").also { require(it.isNotBlank()) }
        val lifetime = tokens.getLong("expires_in").also { require(it in 1..86_400) }
        val jwks = json("${config.issuer}/oauth2/jwks")
        val now = Instant.now()
        val idExpiry = verifyIdToken(tokens.getString("id_token"), jwks, config.issuer, pending.nonce, now.epochSecond)
        val idLifetimeMs = Duration.between(now, Instant.ofEpochSecond(idExpiry)).toMillis()
        return HibiTokens(access, minOf(lifetime * 1000, idLifetimeMs))
    }

    override fun time(access: String): String {
        val value = json("${config.api}/api/v1/time", bearer = access).getString("timestamp")
        require(value.endsWith('Z'))
        Instant.parse(value)
        return value
    }

    private fun json(url: String, form: String? = null, bearer: String? = null): JSONObject {
        val request = URI(url).toURL().openConnection() as HttpsURLConnection
        try {
            request.connectTimeout = 8_000
            request.readTimeout = 8_000
            request.instanceFollowRedirects = false
            request.setRequestProperty("Accept", "application/json")
            if (bearer != null) request.setRequestProperty("Authorization", "Bearer $bearer")
            if (form != null) {
                request.requestMethod = "POST"
                request.doOutput = true
                request.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                request.outputStream.use { it.write(form.toByteArray(Charsets.UTF_8)) }
            }
            if (request.responseCode == 401 && bearer != null) throw HibiUnauthorized()
            require(request.responseCode == 200)
            val bytes = request.inputStream.use { it.readNBytes(65_537) }
            require(bytes.size <= 65_536)
            return JSONObject(String(bytes, Charsets.UTF_8))
        } finally {
            request.disconnect()
        }
    }
}

internal class HibiUnauthorized : Exception()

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
    require(audience == CLIENT || (audience is JSONArray && audience.length() == 1 && audience.getString(0) == CLIENT))
    require(claims.getString("iss") == issuer && claims.optString("azp", CLIENT) == CLIENT)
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
    val timestamp: String? = null,
    val message: String? = null,
)

internal class HibiAuth(
    private val config: HibiEndpoints,
    private val transport: HibiTransport,
    private val clock: () -> Long,
    private val io: (() -> Unit) -> Unit,
    private val main: (() -> Unit) -> Unit,
    private val after: (Long, () -> Unit) -> Unit,
) {
    val enabled = config.configured
    var view by mutableStateOf(HibiView())
        private set
    private var pending: PendingSignIn? = null
    val waitingForBrowser get() = pending != null
    private class Session(val access: String, val expiry: Long)
    private var session: Session? = null
    private var generation = 0

    fun startBrowser(open: (Uri) -> Unit) {
        if (!enabled || view.signedIn || view.busy || pending != null) return
        val flow = PendingSignIn(clock() + FLOW_MS)
        pending = flow
        view = HibiView(pending = true)
        after(FLOW_MS) { if (pending === flow) cancelBrowser() }
        val url = Uri.parse("${config.issuer}/oauth2/authorize").buildUpon()
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("client_id", CLIENT)
            .appendQueryParameter("redirect_uri", config.callback)
            .appendQueryParameter("scope", "openid $SCOPE")
            .appendQueryParameter("state", flow.state)
            .appendQueryParameter("nonce", flow.nonce)
            .appendQueryParameter("code_challenge", flow.challenge)
            .appendQueryParameter("code_challenge_method", "S256").build()
        try { open(url) } catch (_: android.content.ActivityNotFoundException) {
            reset("No browser available")
        }
    }

    fun cancelBrowser() {
        if (pending != null) reset("Sign-in canceled")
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
        io {
            val result = runCatching { transport.exchange(code, flow) }.getOrNull()
            main {
                if (attempt == generation) {
                    if (result == null || started + result.lifetimeMs <= clock()) reset("Sign-in failed")
                    else {
                        val active = Session(result.access, started + result.lifetimeMs)
                        session = active
                        view = HibiView(signedIn = true)
                        after(active.expiry - clock()) { if (session === active) expire() }
                    }
                }
            }
        }
        return true
    }

    fun expire() {
        if (session?.let { clock() >= it.expiry } == true) reset("Session expired. Sign in again.")
    }

    fun loadTime() {
        expire()
        val active = session ?: return
        if (view.busy) return
        view = HibiView(signedIn = true, busy = true)
        io {
            val result = runCatching { transport.time(active.access) }
            main {
                expire()
                if (active === session) {
                    when {
                        result.exceptionOrNull() is HibiUnauthorized -> reset("Session expired. Sign in again.")
                        result.isSuccess -> view = HibiView(signedIn = true, timestamp = result.getOrThrow())
                        else -> view = HibiView(signedIn = true, message = "Server time unavailable")
                    }
                }
            }
        }
    }

    fun signOut() = reset(null)

    private fun reset(message: String?) {
        generation++
        pending = null
        session = null
        view = HibiView(message = message)
    }
}

internal val HibiSession: HibiAuth by lazy {
    val config = HibiEndpoints(BuildConfig.HIBI_ISSUER, BuildConfig.HIBI_API, BuildConfig.HIBI_CALLBACK)
    val handler = Handler(Looper.getMainLooper())
    HibiAuth(config, HibiClient(config), SystemClock::elapsedRealtime, { block -> thread { block() } },
        { block -> handler.post { block() } }, { delay, block -> handler.postDelayed({ block() }, delay) })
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
