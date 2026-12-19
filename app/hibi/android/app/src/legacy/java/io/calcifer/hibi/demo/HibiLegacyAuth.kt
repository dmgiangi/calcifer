package io.calcifer.hibi.demo

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.time.Duration
import java.time.Instant
import java.util.Base64

private const val REFRESH_GRANT = "refresh_token"
private val decoder = Base64.getUrlDecoder()

private const val BASE_SCOPE = "openid hibi.time.read"
private const val OFFLINE = "offline_access"

internal class HibiClient(private val config: HibiEndpoints) : HibiTransport {
    override fun supportsOfflineAccess(): Boolean = try {
        val discovery = hibiJson("${config.issuer}/.well-known/openid-configuration")
        supportsHibiRefresh(discovery, config.issuer)
    } catch (e: HibiHttpStatus) {
        if (e.status == 404 || e.status == 410) false else throw e
    }

    override fun exchange(code: String, pending: PendingSignIn): HibiTokens {
        val tokens = tokenRequest(mapOf("grant_type" to "authorization_code", "client_id" to HIBI_CLIENT,
            "code" to code, "redirect_uri" to config.callback, "code_verifier" to pending.verifier))
        val parsed = parseHibiTokens(tokens, offlineRequested = pending.offline)
        val jwks = hibiJson("${config.issuer}/oauth2/jwks")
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

    override fun api(access: String, call: HibiApiRequest): JSONObject = hibiApi(config.api, access, call)

    private fun tokenRequest(fields: Map<String, String>, rotating: Boolean = false): JSONObject {
        val form = fields.entries.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, Charsets.UTF_8)}" }
        return hibiJson("${config.issuer}/oauth2/token", method = "POST", body = form,
            contentType = "application/x-www-form-urlencoded", rotating = rotating, rejected = { status, error ->
                if (rotating && status in setOf(400, 401, 403) && error()?.optString("error") in setOf(
                        "invalid_grant", "invalid_client", "unauthorized_client", "unsupported_grant_type",
                        "invalid_scope", "access_denied")) throw HibiRefreshRejected()
            })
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

internal fun createHibiSession(context: Application): HibiAuth {
    val config = HibiEndpoints(BuildConfig.HIBI_ISSUER, BuildConfig.HIBI_API, BuildConfig.HIBI_CALLBACK)
    val store = if (config.configured) KeystoreHibiRefreshStore(context, config) else null
    return HibiAuth(config, HibiClient(config), SystemClock::elapsedRealtime, store)
}

internal val hibiSignInHint: String? = "auth.browser_hint"

@Composable internal fun hibiSignInLabel() = hibiText("auth.sign_in")
@Composable internal fun hibiPrivacyNotice(): Pair<String, Uri>? = null
@Composable internal fun hibiAuthMessage(message: HibiMessage) = hibiText(message)

@Suppress("UNUSED_PARAMETER")
internal fun startHibiSignIn(session: HibiAuth, activity: Activity?, openBrowser: (Uri) -> Unit) =
    session.startBrowser(openBrowser)

class HibiCallbackActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action == Intent.ACTION_VIEW && HibiSession.callback(intent.data)) {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
        finish()
    }
}
