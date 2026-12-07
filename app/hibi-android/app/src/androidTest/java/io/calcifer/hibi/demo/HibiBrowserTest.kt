package io.calcifer.hibi.demo

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.AnnotatedString
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HibiBrowserTest {
    private val compose = createEmptyComposeRule()
    @get:Rule val spacesCompose = TestRule { statement, description ->
        // The existing browser-only cases run against the real frame clock.
        if (description.methodName == "sharedSpaces") compose.apply(statement, description) else statement
    }
    private var synchronizeCompose = false
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)
    private val app = context.packageName
    private val utc = Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z")
    private var stage = "reading fixture input"

    @Test fun member() = flow(true)
    @Test fun nonMember() = flow(false)

    @Test fun sharedSpaces() = fixtureCheck("shared-spaces") {
        synchronizeCompose = true
        val users = readFixtureInputs(3)
        val creator = users[0]
        val recipient = users[1]
        val ineligible = users[2]
        val shared = "Fixture shared space"
        val privateSpace = "Fixture private space"

        signIn(creator, allowed = true)
        stage = "creating the shared space"
        openSpaces()
        showInSpaces(EMPTY_SPACES)
        createSpace(shared)
        val sharedTag = membershipTag(shared)
        selectSpace(sharedTag, shared)
        showInSpaces("No pending invitations.")
        stage = "issuing a share code"
        clickInSpaces("Create invitation")
        // Only retain the displayed code in this test process. Do not use a screenshot,
        // clipboard, instrumentation argument, status bundle or private file to hand it off.
        val issued = SemanticsMatcher("issued invitation code") { node ->
            node.config.getOrElse(SemanticsProperties.Text) { emptyList() }
                .any { INVITE_CODE.matches(it.text) }
        }
        val code = waitForNode(issued).performScrollTo().assertIsDisplayed()
            .fetchSemanticsNode().config[SemanticsProperties.Text].single().text
        switchBrowserAccount(signedIn = true)

        signIn(ineligible, allowed = false)
        stage = "checking a denied recipient cannot reach invitations"
        assertSignedOut()
        switchBrowserAccount(signedIn = false)

        signIn(recipient, allowed = true)
        stage = "checking the new recipient starts without memberships"
        openSpaces()
        showInSpaces(EMPTY_SPACES)
        showInSpaces("No active space")
        stage = "entering the share code"
        enterInSpaces("hibi-invite-code", code)
        stage = "checking no membership before confirmation"
        waitForNode(hasText(EMPTY_SPACES)).assertExists()
        stage = "confirming the invitation"
        clickInSpaces("Confirm acceptance")
        stage = "checking the accepted space identifier"
        check(membershipTag(shared) == sharedTag)

        stage = "creating the recipient private space"
        createSpace(privateSpace)
        val privateTag = membershipTag(privateSpace)
        check(privateTag != sharedTag)
        stage = "checking shared space selection on home"
        selectSpace(sharedTag, shared)
        verifyHomeSelection(shared)
        stage = "checking switched private space selection on home"
        openSpaces()
        selectSpace(privateTag, privateSpace)
        verifyHomeSelection(privateSpace)

        stage = "leaving as the invited member"
        openSpaces()
        selectSpace(sharedTag, shared)
        leaveSelectedSpace()
        showInSpaces("No active space")
        check(membershipTag(privateSpace) == privateTag)
        compose.onNodeWithTag(sharedTag).assertDoesNotExist()
        switchBrowserAccount(signedIn = true)

        signIn(creator, allowed = true)
        stage = "leaving as the last member"
        openSpaces()
        check(membershipTag(shared) == sharedTag)
        compose.onNodeWithTag(privateTag).assertDoesNotExist()
        selectSpace(sharedTag, shared)
        leaveSelectedSpace()
        showInSpaces(EMPTY_SPACES)
        verifyHomeSelection(null)
    }

    @Test fun restoreAndRenewConcurrently() = fixtureCheck("concurrent") { status ->
        stage = "restoring after process death"
        launchHibi()
        observeProtectedTime(status)
        stage = "waiting for access expiry"
        val lifetime = checkNotNull(InstrumentationRegistry.getArguments().getString("hibiAccessSeconds")).toLong()
        check(lifetime in 1..20)
        SystemClock.sleep((lifetime + 1) * 1_000)
        stage = "running concurrent protected requests"
        // Start both while the main loop is in the same turn, before it can
        // process a refresh completion and publish a replacement token.
        val results = runBlocking {
            withTimeout(15_000) {
                withContext(Dispatchers.Main.immediate) {
                    List(2) { async(start = CoroutineStart.UNDISPATCHED) { HibiSession.loadProtectedTime() } }.awaitAll()
                }
            }
        }
        results.forEachIndexed { index, value ->
            check(utc.matcher(value).matches())
            status.putString("hibiObservedUtc${index + 1}", value)
        }
    }

    @Test fun restoreAgain() = fixtureCheck("restored") { status ->
        stage = "restoring the replacement credential"
        launchHibi()
        observeProtectedTime(status)
    }

    @Test fun restoreRejected() = fixtureCheck("reauthenticate") {
        stage = "requiring sign in after renewal denial"
        launchHibi()
        appText("Session denied. Sign in again.", 15_000)
        appText("Sign in")
        check(device.currentPackageName == app)
        check(!device.hasObject(By.pkg(app).text("Get server time")))
        check(!device.hasObject(By.pkg(app).text(utc)))
    }

    private fun fixtureOnly() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("hibiIsolatedFixture") == "true")
        check(app == "io.calcifer.hibi.demo.fixture")
    }

    private fun fixtureCheck(result: String, checkOutcome: (Bundle) -> Unit) {
        fixtureOnly()
        try {
            val status = Bundle()
            checkOutcome(status)
            status.putString("hibiResult", result)
            instrumentation.sendStatus(Activity.RESULT_OK, status)
        } catch (_: Exception) {
            fail("Hibi browser flow failed at: $stage")
        } catch (_: AssertionError) {
            // Compose assertion messages can include the UI tree, including an issued code.
            fail("Hibi browser flow failed at: $stage")
        }
    }

    private fun launchHibi() {
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun observeProtectedTime(status: Bundle) {
        appText("Signed in", 15_000)
        appText("Get server time").click()
        val value = checkNotNull(device.wait(Until.findObject(By.pkg(app).text(utc)), 15_000)).text
        check(utc.matcher(value).matches() && device.currentPackageName == app)
        status.putString("hibiObservedUtc", value)
    }

    private fun flow(allowed: Boolean) = fixtureCheck(if (allowed) "authorized" else "denied") { status ->
        signIn(readFixtureInputs(1).single(), allowed)
        if (allowed) {
            stage = "reading protected time"
            observeProtectedTime(status)
        } else {
            assertSignedOut()
        }
        stage = "capturing only the Hibi result screen"
        check(device.currentPackageName == app)
        captureHibiWindow()
    }

    private fun readFixtureInputs(count: Int): List<List<String>> {
        val input = File(context.filesDir, "hibi-login")
        val fields = try { input.readLines() } finally { input.delete() }
        check(fields.size == 2 * count)
        return fields.chunked(2)
    }

    private fun signIn(fields: List<String>, allowed: Boolean) {
        stage = "opening Hibi"
        launchHibi()
        appText("Sign in").click()
        stage = "waiting for issuer login in Chrome"
        val edits = loginFields()
        stage = "entering fixture credentials in Chrome"
        edits[0].text = fields[0]
        edits[1].text = fields[1]
        // Hide the soft keyboard so the submit button is not obscured.
        if (device.hasObject(By.pkg("com.google.android.inputmethod.latin"))) device.pressBack()
        stage = "submitting issuer login in Chrome"
        chromeButton("Sign in").click()
        stage = "waiting for Hibi callback"
        val result = waitForCallback()
        stage = when (result) {
            "Sign-in failed" -> "exchanging or validating the returned tokens"
            "Sign-in canceled" -> "returning from the browser without a callback"
            "Invalid sign-in response" -> "validating callback state"
            else -> "checking authorization outcome"
        }
        check(result == (if (allowed) "Signed in" else "Access denied") && device.currentPackageName == app)
    }

    private fun assertSignedOut() {
        check(!device.hasObject(By.pkg(app).text("Signed in")))
        check(!device.hasObject(By.pkg(app).text("Get server time")))
        check(!device.hasObject(By.pkg(app).text("Spaces")))
        check(!device.hasObject(By.pkg(app).text(utc)))
    }

    private fun switchBrowserAccount(signedIn: Boolean) {
        if (signedIn) {
            stage = "signing out of Hibi"
            clickInSpaces("Sign out")
            appText("Sign in")
            assertSignedOut()
        }
        // Hibi signs out of its own session, not Chrome's issuer session.
        stage = "signing out of the isolated issuer"
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("${BuildConfig.HIBI_ISSUER}/session"))
            .setPackage(CHROME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        chromeButton("Sign out").click()
        loginFields()
    }

    private fun chromeButton(text: String): UiObject2 = checkNotNull(
        device.wait(Until.findObject(By.pkg(CHROME).text(text).clazz("android.widget.Button")), 8_000),
    )

    private fun waitForNode(matcher: SemanticsMatcher) = compose.onNode(matcher).also {
        compose.waitUntil(timeoutMillis = 15_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().size == 1 }
    }

    private fun openSpaces() { appText("Spaces").click() }
    private fun showInSpaces(text: String) = waitForNode(hasText(text)).performScrollTo().assertIsDisplayed()
    private fun clickInSpaces(text: String) {
        waitForNode(hasText(text) and isEnabled()).performScrollTo().performClick()
    }
    private fun enterInSpaces(tag: String, value: String) {
        // Set through the same field semantics without opening an IME over the controls.
        compose.onNodeWithTag(tag).performScrollTo().performSemanticsAction(SemanticsActions.SetText) {
            check(it(AnnotatedString(value)))
        }
    }

    private fun createSpace(name: String) {
        enterInSpaces("hibi-space-name", name)
        clickInSpaces("Create space")
    }

    private fun membershipTag(name: String): String = showInSpaces(name).fetchSemanticsNode()
        .config[SemanticsProperties.TestTag].also { check(it.startsWith("hibi-space-")) }

    private fun selectSpace(tag: String, name: String) {
        compose.onNodeWithTag(tag).performScrollTo().performClick()
        showInSpaces("Active space: $name")
    }

    private fun verifyHomeSelection(name: String?) {
        clickInSpaces("Back to home")
        compose.onNodeWithText(name?.let { "Active space: $it" } ?: "No active space").assertIsDisplayed()
    }

    private fun leaveSelectedSpace() {
        showInSpaces("No pending invitations.")
        clickInSpaces("Leave space")
        clickInSpaces("Confirm leave")
    }

    private fun waitForCallback(): String {
        val result = By.pkg(app).text(Pattern.compile(
            "Signed in|Access denied|Sign-in failed|Sign-in canceled|Invalid sign-in response",
        ))
        val heading = By.pkg(CHROME).text("Approve offline access")
        val allowText = By.pkg(CHROME).text("Allow offline access")
        val allowDescription = By.pkg(CHROME).desc("Allow offline access")
        val deadline = SystemClock.elapsedRealtime() + 25_000
        var approved = false
        var sawConsent = false
        var lastScroll = 0L
        while (SystemClock.elapsedRealtime() < deadline) {
            if (synchronizeCompose) compose.waitForIdle()
            device.findObject(result)?.let { return it.text }
            if (!approved && device.currentPackageName == CHROME) {
                if (device.hasObject(heading)) {
                    sawConsent = true
                    stage = "waiting for offline approval button"
                }
                val allow = device.findObject(allowText) ?: device.findObject(allowDescription)
                if (allow != null) {
                    stage = "approving offline access"
                    allow.click()
                    approved = true
                    stage = "waiting for Hibi callback after offline approval"
                } else if (sawConsent && SystemClock.elapsedRealtime() - lastScroll >= 800) {
                    // The permissions list can put the real Chrome button below the fold.
                    val x = device.displayWidth / 2
                    val height = device.displayHeight
                    device.swipe(x, height * 3 / 4, x, height / 3, 20)
                    lastScroll = SystemClock.elapsedRealtime()
                }
            }
            SystemClock.sleep(150)
        }
        error("issuer did not return to Hibi")
    }

    private fun captureHibiWindow() {
        // Copy Hibi's activity surface, not the display (browser, keyboard and notifications).
        val copied = CountDownLatch(1)
        lateinit var image: Bitmap
        var success = false
        instrumentation.waitForIdleSync()
        instrumentation.runOnMainSync {
            val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<MainActivity>().single()
            val decor = activity.window.decorView
            image = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
            PixelCopy.request(activity.window, image, { result ->
                success = result == PixelCopy.SUCCESS
                copied.countDown()
            }, Handler(Looper.getMainLooper()))
        }
        check(copied.await(5, TimeUnit.SECONDS) && success)
        File(context.cacheDir, "hibi-result.png").outputStream().use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    private fun appText(value: String, timeout: Long = 10_000): UiObject2 {
        val selector = By.pkg(app).text(value)
        if (!synchronizeCompose) return checkNotNull(device.wait(Until.findObject(selector), timeout))
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (SystemClock.elapsedRealtime() < deadline) {
            compose.waitForIdle()
            device.findObject(selector)?.let { return it }
            SystemClock.sleep(100)
        }
        error("expected fixture app text unavailable")
    }

    private fun loginFields(): List<UiObject2> {
        val end = SystemClock.elapsedRealtime() + 40_000
        val consent = listOf("Use without an account", "Continue without an account", "No thanks",
            "Accept & continue", "Got it", "Continue")
        while (SystemClock.elapsedRealtime() < end) {
            val fields = device.findObjects(By.pkg(CHROME).clazz("android.widget.EditText"))
                .filter { it.resourceName != "$CHROME:id/url_bar" }
            if (fields.size == 2) return fields
            consent.firstNotNullOfOrNull { device.findObject(By.pkg(CHROME).text(it)) }?.click()
            SystemClock.sleep(350)
        }
        error("issuer login form unavailable")
    }

    private companion object {
        const val CHROME = "com.android.chrome"
        const val EMPTY_SPACES = "You don’t belong to any spaces yet."
        val INVITE_CODE = Regex("[a-f0-9]{48}")
    }
}
