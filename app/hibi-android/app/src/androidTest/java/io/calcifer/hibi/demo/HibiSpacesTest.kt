package io.calcifer.hibi.demo

import android.net.Uri
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.AnnotatedString
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HibiSpacesTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val config = HibiEndpoints("https://issuer.example.test", "https://api.example.test", "fixture:/callback")
    private val api = SpacesApi()
    private val auth = HibiAuth(config, api, { 10_000L }, worker = Dispatchers.Unconfined)
    private var browser: Uri? = null
    private var shared: String? = null

    private fun setUp(): StateRestorationTester {
        // MainActivity has already installed its content; replace it just as HibiAuthTest does.
        val contentRule = object : ComposeContentTestRule by compose {
            override fun setContent(composable: @Composable () -> Unit) {
                compose.runOnIdle { compose.activity.setContent(content = composable) }
            }
        }
        val tester = StateRestorationTester(contentRule)
        tester.setContent { HibiScreen(auth, shareInvite = { shared = it }) { browser = it } }
        signIn()
        openSpaces()
        return tester
    }

    private fun signIn() {
        compose.onNodeWithText("Sign in").performClick()
        compose.runOnIdle {
            val state = requireNotNull(browser).getQueryParameter("state")
            val callback = Uri.parse("${config.callback}?code=fixture&state=$state")
            assertTrue(auth.callback(callback))
        }
    }

    private fun openSpaces() { compose.onNodeWithText("Spaces").performClick() }
    private fun click(text: String) { compose.onNodeWithText(text).performScrollTo().performClick() }
    private fun select(id: String) { compose.onNodeWithTag("hibi-space-$id").performScrollTo().performClick() }
    private fun show(text: String) { compose.onNodeWithText(text).performScrollTo().assertIsDisplayed() }
    private fun enter(tag: String, text: String) {
        compose.onNodeWithTag(tag).performScrollTo().performSemanticsAction(SemanticsActions.SetText) {
            check(it(AnnotatedString(text)))
        }
    }

    @Test fun createShareRevokeAndLeaveLastMembership() {
        setUp()
        show("You don’t belong to any spaces yet.")
        enter("hibi-space-name", "Garden")
        click("Create space")
        select(A)
        show("Active space: Garden")
        click("Create invitation")
        show(ISSUED_CODE)
        click("Share code")
        compose.runOnIdle { assertEquals(ISSUED_CODE, shared) }
        compose.onNodeWithTag("hibi-revoke-$INVITE").performScrollTo().performClick()
        show("No pending invitations.")
        compose.onNodeWithText(ISSUED_CODE).assertDoesNotExist()
        click("Create invitation")
        click("Leave space")
        compose.runOnIdle { assertEquals(0, api.leaves) }
        click("Confirm leave")
        show("No active space")
        show("You don’t belong to any spaces yet.")
        compose.onNodeWithText(ISSUED_CODE).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, api.leaves)
            assertEquals(1, api.revocations)
        }
        click("Back to home")
        compose.onNodeWithText("No active space").assertIsDisplayed()
    }

    @Test fun explicitAcceptanceAndSameNameSelectionAcrossScreens() {
        api.memberships[A] = "Garden"
        setUp()
        enter("hibi-invite-code", "unavailable")
        compose.runOnIdle { assertEquals(0, api.accepts) }
        click("Confirm acceptance")
        show("This invitation is unavailable.")
        compose.onNodeWithTag("hibi-space-$B").assertDoesNotExist()

        enter("hibi-invite-code", "join-code")
        compose.runOnIdle { assertEquals(1, api.accepts) }
        click("Confirm acceptance")
        compose.onNodeWithTag("hibi-space-$A").assertTextEquals("Garden ($A)")
        compose.onNodeWithTag("hibi-space-$B").assertTextEquals("Garden ($B)")
        select(A)
        show("Active space: Garden ($A)")
        click("Back to home")
        compose.onNodeWithText("Active space: Garden ($A)").assertIsDisplayed()
        openSpaces()
        compose.onNodeWithTag("hibi-space-$A").assertIsSelected()
        select(B)
        show("Active space: Garden ($B)")
        click("Back to home")
        compose.onNodeWithText("Active space: Garden ($B)").assertIsDisplayed()

        compose.runOnIdle { api.memberships.remove(B) }
        openSpaces() // The membership refresh drops the selected ID while keeping the other Garden.
        show("No active space")
        compose.onNodeWithTag("hibi-space-$A").assertTextEquals("Garden")
        compose.onNodeWithTag("hibi-space-$B").assertDoesNotExist()
        click("Back to home")
        compose.onNodeWithText("No active space").assertIsDisplayed()
    }

    @Test fun inviteDraftIsNotSavedAndAccountChangeClearsSpaceState() {
        api.memberships[A] = "Garden"
        val savedState = setUp()
        select(A)
        enter("hibi-invite-code", "unsubmitted-draft")
        savedState.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Active space: Garden").assertIsDisplayed()
        openSpaces()
        compose.onNodeWithText("Confirm acceptance").performScrollTo().assertIsNotEnabled()
        click("Create invitation")
        show(ISSUED_CODE)
        enter("hibi-invite-code", "second-unsubmitted-draft")
        val old = checkNotNull(auth.spaces)
        click("Sign out")
        compose.runOnIdle {
            assertEquals(HibiSpacesView(), old.view)
            assertTrue(auth.spaces == null)
        }
        signIn()
        openSpaces()
        show("You don’t belong to any spaces yet.")
        show("No active space")
        compose.onNodeWithText(ISSUED_CODE).assertDoesNotExist()
        compose.onNodeWithText("Confirm acceptance").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(ACCOUNT_2, auth.spaces?.view?.accountId)
            assertEquals(0, api.accepts)
        }
    }

    private class SpacesApi : HibiTransport {
        val memberships = linkedMapOf<String, String>()
        var accepts = 0
        var leaves = 0
        var revocations = 0
        private var logins = 0
        private var pendingInvite = false

        override fun supportsOfflineAccess() = false
        override fun exchange(code: String, pending: PendingSignIn): HibiTokens = HibiTokens("fixture-${++logins}", 300_000)
        override fun refresh(credential: String): HibiTokens = error("Unexpected refresh")
        override fun time(access: String): String = error("Unexpected time request")

        override fun api(access: String, call: HibiApiRequest): JSONObject = when (call.method to call.path) {
            "POST" to "/api/v1/account" -> JSONObject().put("account_id", if (logins == 1) ACCOUNT_1 else ACCOUNT_2)
            "GET" to "/api/v1/spaces" -> JSONObject().put("spaces", JSONArray().also { list ->
                if (logins == 1) memberships.forEach { (id, name) -> list.put(space(id, name)) }
            })
            "POST" to "/api/v1/spaces" -> space(A, checkNotNull(call.body).getString("name")).also {
                memberships[A] = it.getString("name")
            }
            "GET" to "/api/v1/spaces/$A" -> space(A, memberships.getValue(A))
            "GET" to "/api/v1/spaces/$B" -> space(B, memberships.getValue(B))
            "GET" to "/api/v1/spaces/$A/invitations", "GET" to "/api/v1/spaces/$B/invitations" ->
                JSONObject().put("invitations", JSONArray().also { if (pendingInvite) it.put(invite()) })
            "POST" to "/api/v1/spaces/$A/invitations" -> invite().put("code", ISSUED_CODE).also { pendingInvite = true }
            "DELETE" to "/api/v1/spaces/$A/invitations/$INVITE" -> JSONObject().also {
                check(pendingInvite)
                revocations++
                pendingInvite = false
            }
            "POST" to "/api/v1/spaces/$A/leave" -> JSONObject().also {
                leaves++
                pendingInvite = false
                check(memberships.remove(A) != null)
            }
            "POST" to "/api/v1/invitations/accept" -> {
                accepts++
                if (call.body?.getString("code") != "join-code") {
                    throw HibiApiFailure(hibiApiError(404, "invitation_unavailable"))
                }
                memberships[B] = "Garden"
                space(B, "Garden")
            }
            else -> error("Unexpected endpoint")
        }

        private fun space(id: String, name: String) = JSONObject().put("id", id).put("name", name)
        private fun invite() = JSONObject().put("id", INVITE).put("expires_at", "2026-12-14T12:34:56Z")
    }

    private companion object {
        const val ACCOUNT_1 = "00000000-0000-0000-0000-000000000001"
        const val ACCOUNT_2 = "00000000-0000-0000-0000-000000000002"
        const val A = "10000000-0000-0000-0000-000000000001"
        const val B = "10000000-0000-0000-0000-000000000002"
        const val INVITE = "20000000-0000-0000-0000-000000000001"
        const val ISSUED_CODE = "synthetic-share-code"
    }
}
