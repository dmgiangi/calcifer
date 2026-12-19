package io.calcifer.hibi.demo

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException

private const val AUTH = "/api/v1/auth"

internal class HibiChallenge(val nonce: String, val lifetimeMs: Long)

internal interface HibiAssertionTransport : HibiTransport {
    fun challenge(): HibiChallenge
    fun exchange(assertion: String, activationCode: String?): HibiTokens
}

internal fun isHibiActivationCode(code: CharSequence): Boolean =
    code.length == 64 && code.all { it in '0'..'9' || it in 'a'..'f' }

internal fun hibiGoogleSessionBody(assertion: String, activationCode: String?): String {
    require(activationCode == null || isHibiActivationCode(activationCode))
    return JSONObject().put("id_token", assertion).apply {
        if (activationCode != null) put("activation_code", activationCode)
    }.toString()
}

internal fun hibiSessionRefreshStore(
    context: Context, origin: String, audience: String, name: String = "hibi-session-refresh-v1",
) = KeystoreHibiRefreshStore(context, listOf("hibi-session", origin, audience), name)

/** The assertion adapter replaces only the account chooser; Hibi owns the challenge and session exchange. */
internal fun HibiAuth.startAssertionSignIn(
    transport: HibiAssertionTransport,
    clock: () -> Long,
    activationCode: String? = null,
    obtainAssertion: suspend (nonce: String) -> String,
) {
    require(activationCode == null || isHibiActivationCode(activationCode))
    startSignIn(assertion = { isCurrent ->
        val started = clock()
        val challenge = assertionRequest { withContext(Dispatchers.IO) { transport.challenge() } }
        fun checkChallenge() {
            if (!isCurrent()) throw HibiSessionFailure(HibiMessage("auth.error.canceled"))
            if (clock() - started >= challenge.lifetimeMs) {
                throw HibiSessionFailure(HibiMessage("auth.error.invalid_response"))
            }
        }
        checkChallenge()
        obtainAssertion(challenge.nonce).also {
            checkChallenge()
            if (it.isBlank()) throw HibiSessionFailure(HibiMessage("auth.error.invalid_response"))
        }
    }, exchange = { assertion -> assertionRequest { transport.exchange(assertion, activationCode) } })
}

private inline fun <T> assertionRequest(block: () -> T): T = try {
    block()
} catch (e: HibiHttpStatus) {
    val key = if (e.status == 401 || e.status == 403) "auth.error.access_denied" else "auth.error.sign_in_failed"
    throw HibiSessionFailure(HibiMessage(key))
} catch (_: IOException) {
    throw HibiSessionFailure(HibiNetworkUnavailable)
}

// Hibi's protocol does not depend on which adapter supplied the identity assertion.
internal class HibiSessionClient(private val origin: String) : HibiAssertionTransport {
    override fun challenge(): HibiChallenge {
        val response = hibiJson("$origin$AUTH/google/challenge", method = "POST")
        return HibiChallenge(response.sessionText("nonce"), hibiLifetimeMs(response))
    }

    override fun exchange(assertion: String, activationCode: String?): HibiTokens = sessionTokens(hibiJson(
        "$origin$AUTH/google/session", method = "POST", body = hibiGoogleSessionBody(assertion, activationCode),
    ))

    override fun refresh(credential: String): HibiTokens = sessionTokens(hibiJson(
        "$origin$AUTH/session/refresh", method = "POST", body = refreshBody(credential), rotating = true,
        rejected = { status, _ -> if (status == 401) throw HibiRefreshRejected() },
    ))

    override fun revoke(credential: String) {
        hibiJson("$origin$AUTH/session/revoke", method = "POST", body = refreshBody(credential), success = 204)
    }

    override fun api(access: String, call: HibiApiRequest): JSONObject = hibiApi(origin, access, call)

    private fun refreshBody(credential: String) = JSONObject().put("refresh_token", credential).toString()

    private fun sessionTokens(response: JSONObject): HibiTokens {
        val access = response.sessionText("access_token")
        val refresh = response.sessionText("refresh_token")
        require(access != refresh)
        return HibiTokens(access, hibiLifetimeMs(response), refresh)
    }

    private fun JSONObject.sessionText(field: String): String =
        (get(field) as? String)?.takeIf(::usableRefreshCredential) ?: error("Invalid Hibi session response")
}
