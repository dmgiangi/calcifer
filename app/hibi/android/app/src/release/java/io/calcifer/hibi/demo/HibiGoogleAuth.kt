package io.calcifer.hibi.demo

import android.app.Activity
import android.app.Application
import android.net.Uri
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.credentials.CredentialManager
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.NoCredentialException

private const val NO_GOOGLE_ACCOUNT = "auth.error.no_google_account"
private val privacyUrl = Uri.parse("https://hibi.calcifer.tech/privacy")
internal val hibiSignInHint: String? = null

@Composable internal fun hibiSignInLabel() = stringResource(R.string.hibi_sign_in_google)
@Composable internal fun hibiPrivacyNotice(): Pair<String, Uri>? = stringResource(R.string.hibi_privacy_notice) to privacyUrl

@Composable internal fun hibiAuthMessage(message: HibiMessage) = if (message.key == NO_GOOGLE_ACCOUNT) {
    stringResource(R.string.hibi_google_account_unavailable)
} else hibiText(message)

private val client: HibiAssertionTransport = HibiSessionClient(BuildConfig.HIBI_API)

internal fun createHibiSession(context: Application): HibiAuth {
    val audience = BuildConfig.HIBI_GOOGLE_CLIENT_ID
    val store = if (audience.isEmpty()) null else hibiSessionRefreshStore(context, BuildConfig.HIBI_API, audience)
    return HibiAuth(null, client, SystemClock::elapsedRealtime, store,
        enabled = store != null, revocable = true, canDeleteAccount = true)
}

@Suppress("UNUSED_PARAMETER") // Same screen entry point as the browser fixture.
internal fun startHibiSignIn(session: HibiAuth, activity: Activity?, openBrowser: (Uri) -> Unit) {
    session.startAssertionSignIn(client, SystemClock::elapsedRealtime) { nonce ->
        val host = activity?.takeUnless { it.isFinishing || it.isDestroyed } ?: signInFailure("auth.error.canceled")
        val request = HibiGoogleCredential.request(BuildConfig.HIBI_GOOGLE_CLIENT_ID, nonce)
        val response = try {
            CredentialManager.create(host).getCredential(host, request).credential
        } catch (_: GetCredentialCancellationException) {
            signInFailure("auth.error.canceled")
        } catch (_: NoCredentialException) {
            signInFailure(NO_GOOGLE_ACCOUNT)
        }
        HibiGoogleCredential.assertion(response) ?: signInFailure("auth.error.invalid_response")
    }
}

private fun signInFailure(key: String): Nothing = throw HibiSessionFailure(HibiMessage(key))
