package io.calcifer.hibi.demo

import android.net.Uri
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64

@RunWith(AndroidJUnit4::class)
class HibiAuthTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private var now = 10_000L
    private var exchanges = 0
    private var requests = 0
    private var failMemberships = false
    private var offline = false
    private var failDiscovery = false
    private var browser: Uri? = null
    private val navigation = TestHibiNavigationStore()
    private val config = HibiEndpoints("https://issuer.example.test", "https://api.example.test",
        "io.calcifer.hibi.fixture:/oauth2/callback")
    private val auth = HibiAuth(config, object : HibiTransport {
        override fun supportsOfflineAccess(): Boolean {
            check(!failDiscovery)
            return offline
        }
        override fun refresh(credential: String): HibiTokens = error("Legacy sessions never refresh")
        override fun exchange(code: String, pending: PendingSignIn): HibiTokens {
            assertEquals("test-code", code)
            assertTrue(pending.verifier.isNotBlank())
            exchanges++
            return HibiTokens("not-a-real-token", 1000)
        }
        override fun api(access: String, call: HibiApiRequest): JSONObject {
            assertEquals("not-a-real-token", access)
            return when (call.method to call.path) {
                "POST" to "/api/v1/account" -> JSONObject().put("account_id", "00000000-0000-0000-0000-000000000001")
                "GET" to "/api/v1/spaces" -> {
                    requests++
                    check(!failMemberships)
                    JSONObject().put("spaces", JSONArray().put(testSpace()))
                }
                "GET" to "/api/v1/spaces/$SPACE_ID" -> testSpace()
                "GET" to "/api/v1/spaces/$SPACE_ID/invitations" -> JSONObject().put("invitations", JSONArray())
                "GET" to "/api/v1/spaces/$SPACE_ID/shopping/carts" -> JSONObject().put("carts", JSONArray())
                else -> error("Unexpected endpoint")
            }
        }
    }, { now }, worker = Dispatchers.Unconfined)

    private fun start(): Uri {
        compose.onNodeWithText("Sign in").performClick()
        return requireNotNull(browser)
    }

    private fun callback(state: String?) = Uri.parse("${config.callback}?code=test-code&state=$state")

    private fun showScreen() = compose.runOnIdle {
        compose.activity.setContent { HibiScreen(auth, navigation = navigation) { browser = it } }
    }

    private fun accountButton() = compose.onNode(hasTestTag("hibi-account") and hasContentDescription("Account"))

    private fun testSpace() = JSONObject().put("id", SPACE_ID).put("name", SPACE_NAME)

    @Test fun cancelAndInvalidResponseDoNotExchange() {
        showScreen()
        val initial = start()
        assertEquals("S256", initial.getQueryParameter("code_challenge_method"))
        assertEquals(config.callback, initial.getQueryParameter("redirect_uri"))
        assertEquals("openid hibi.time.read", initial.getQueryParameter("scope"))
        assertFalse(initial.queryParameterNames.contains("prompt"))
        assertFalse(initial.queryParameterNames.contains("client_secret"))
        compose.onNodeWithText("Cancel sign-in").performClick()
        compose.onNodeWithText("Sign-in canceled").assertIsDisplayed()
        compose.runOnIdle { assertFalse(auth.callback(callback(initial.getQueryParameter("state")))) }
        val invalidResponses: List<(String) -> Uri> = listOf(
            { callback(initial.getQueryParameter("state")) },
            { Uri.parse("${config.callback}/?code=test-code&state=$it") },
            { callback(it).buildUpon().appendQueryParameter("state", it).build() },
            { callback(it).buildUpon().appendQueryParameter("error", "access_denied").build() },
            { now += 300_000; callback(it) },
        )
        for (response in invalidResponses) {
            val state = requireNotNull(start().getQueryParameter("state"))
            compose.runOnIdle { assertTrue(auth.callback(response(state))) }
            compose.onNodeWithText("Invalid sign-in response").assertIsDisplayed()
            accountButton().assertDoesNotExist()
        }
        val state = start().getQueryParameter("state")
        compose.runOnIdle { assertTrue(auth.callback(Uri.parse("${config.callback}?error=access_denied&state=$state"))) }
        compose.onNodeWithText("Access denied").assertIsDisplayed()
        accountButton().assertDoesNotExist()
        compose.onNode(hasTestTag("hibi-space-picker")).assertDoesNotExist()
        assertEquals(0, exchanges)
        assertEquals(0, requests)
    }

    @Test fun offlineAccessRequiresDiscoveryAndConsent() {
        showScreen()
        compose.runOnIdle { failDiscovery = true }
        compose.onNodeWithText("Sign in").performClick()
        compose.onNodeWithText("Network unavailable. Try again.").assertIsDisplayed()
        assertTrue(browser == null)
        compose.runOnIdle {
            failDiscovery = false
            offline = true
        }
        val url = start()
        assertEquals("openid hibi.time.read offline_access", url.getQueryParameter("scope"))
        assertEquals("consent", url.getQueryParameter("prompt"))
        assertEquals("S256", url.getQueryParameter("code_challenge_method"))
    }

    @Test fun verifiesSignedIdTokenAndAllowableIssuanceSkew() {
        val key = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val public = key.public as RSAPublicKey
        val encoder = Base64.getUrlEncoder().withoutPadding()
        fun b64(bytes: ByteArray) = encoder.encodeToString(bytes)
        val header = b64("""{"alg":"RS256","kid":"test-id"}""".toByteArray())
        val jwks = JSONObject().put("keys", JSONArray().put(JSONObject().put("kid", "test-id")
            .put("kty", "RSA").put("n", b64(public.modulus.toByteArray())).put("e", b64(public.publicExponent.toByteArray()))))
        val claims = JSONObject().put("iss", config.issuer).put("aud", "hibi-android").put("sub", "fixture")
            .put("nonce", "expected-nonce").put("iat", 101).put("exp", 130)
        fun token(overrides: Map<String, Any> = emptyMap()): String {
            val body = JSONObject(claims.toString()).apply { overrides.forEach { (k, v) -> put(k, v) } }
            val signingInput = "$header.${b64(body.toString().toByteArray())}"
            val signature = Signature.getInstance("SHA256withRSA").apply {
                initSign(key.private)
                update(signingInput.toByteArray())
            }.sign()
            return "$signingInput.${b64(signature)}"
        }
        fun validate(overrides: Map<String, Any> = emptyMap()) =
            verifyIdToken(token(overrides), jwks, config.issuer, "expected-nonce", 100)
        assertEquals(130L, validate())
        val signed = token()
        val invalidSignature = Base64.getUrlDecoder().decode(signed.substringAfterLast('.')).apply {
            this[0] = (this[0].toInt() xor 1).toByte()
        }
        assertTrue("must reject invalid signature", runCatching {
            verifyIdToken("${signed.substringBeforeLast('.')}.${b64(invalidSignature)}", jwks,
                config.issuer, "expected-nonce", 100)
        }.isFailure)
        for ((claim, bad) in mapOf("nonce" to "wrong", "iss" to "https://other.example.test",
            "aud" to "hibi-api", "exp" to 100, "iat" to 131, "nbf" to 101)) {
            assertTrue("must reject $claim", runCatching { validate(mapOf(claim to bad)) }.isFailure)
        }
    }

    @Test fun callbackSessionRetriesProtectedSpacesAndExpires() {
        showScreen()
        val state = start().getQueryParameter("state")
        compose.runOnIdle {
            failMemberships = true
            assertTrue(auth.callback(callback(state)))
        }
        accountButton().assertIsDisplayed()
        compose.onNodeWithText(SPACE_NAME).assertDoesNotExist()
        assertEquals(1, requests)

        compose.runOnIdle { failMemberships = false }
        compose.onNodeWithText("Retry").assertIsDisplayed().performClick()
        compose.onNodeWithText(SPACE_NAME).assertIsDisplayed()
        assertEquals(2, requests)

        compose.runOnIdle {
            now += 1_000
            checkNotNull(auth.spaces).refreshMemberships()
        }
        compose.onNodeWithText("Session expired. Sign in again.").assertIsDisplayed()
        compose.onNodeWithText("Sign in").assertIsDisplayed()
        accountButton().assertDoesNotExist()
        compose.onNodeWithText(SPACE_NAME).assertDoesNotExist()
        assertEquals(2, requests)
    }

    private companion object {
        const val SPACE_ID = "10000000-0000-0000-0000-000000000001"
        const val SPACE_NAME = "Fixture Garden"
    }
}
