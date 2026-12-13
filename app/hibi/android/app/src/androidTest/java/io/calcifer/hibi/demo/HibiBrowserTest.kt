package io.calcifer.hibi.demo

import android.app.Activity
import android.app.LocaleManager
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.PixelCopy
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.AnnotatedString
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Configurator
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
        // Only cases that inspect Compose semantics need the Compose rule.
        if (description.methodName in setOf("catalogUpdate", "catalogRelaunch", "member", "sharedSpaces", "offlineConsent",
                "restoreAndRenewConcurrently", "restoreAgain")) {
            compose.apply(statement, description)
        } else statement
    }
    private var synchronizeCompose = false
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)
    private val app = context.packageName
    private var stage = "reading fixture input"

    @Test fun member() = flow(true)
    @Test fun nonMember() = flow(false)

    @Test fun catalogUpdate() = fixtureCheck("catalog") {
        stage = "opening Hibi with the pinned English locale"
        launchHibi()
        stage = "waiting for the first published catalog"
        // This hint is only rendered after installation. Until the second publication,
        // the sign-in label remains unchanged; there is no need to race the first request.
        waitForNode(hasText("Fixture catalog ready")).assertIsDisplayed()
        compose.onNode(hasText("Sign in")).assertIsDisplayed()
        val activity = checkNotNull(activityAt(Stage.RESUMED))
        stage = "leaving Hibi in the background"
        instrumentation.runOnMainSync { activity.moveTaskToBack(true) }
        check(device.wait({ activityAt(Stage.STOPPED) === activity }, 15_000) == true)
        stage = "applying a newer catalog on foreground return"
        launchHibi()
        waitForNode(hasText(NEW_CATALOG_SIGN_IN)).assertIsDisplayed()
        check(activityAt(Stage.RESUMED) === activity)
        compose.onNode(hasText("Sign in")).assertDoesNotExist()
    }

    @Test fun catalogRelaunch() = fixtureCheck("catalog") {
        stage = "restoring catalog wording after process death"
        launchHibi()
        waitForNode(hasText(NEW_CATALOG_SIGN_IN)).assertIsDisplayed()
        compose.onNode(hasText("Sign in")).assertDoesNotExist()
    }

    private fun activityAt(stage: Stage): MainActivity? {
        var activity: MainActivity? = null
        instrumentation.runOnMainSync {
            activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(stage)
                .filterIsInstance<MainActivity>().singleOrNull()
        }
        return activity
    }

    @Test fun offlineConsent() = fixtureCheck("offline-consent") {
        synchronizeCompose = true
        val (creator, recipient, ineligible) = readFixtureInputs(3)
        signIn(creator, allowed = true)
        switchBrowserAccount(signedIn = true)
        signIn(ineligible, allowed = false)
        switchBrowserAccount(signedIn = false)
        signIn(recipient, allowed = true)
        switchBrowserAccount(signedIn = true)
        signIn(creator, allowed = true)
    }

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
        verifySectionSelection(null)
        waitForNode(hasText(EMPTY_SPACES)).assertIsDisplayed()
        createSpace(shared)
        val sharedTag = membershipTag(shared)
        stage = "adding Italian catalog and manual items to the shared cart"
        addSharedShoppingItems()
        stage = "issuing a share code"
        openSpaceAction("invite")
        clickInSpaces("Create invitation")
        // Only retain the displayed code in this test process. Do not use a screenshot,
        // clipboard, instrumentation argument, status bundle or private file to hand it off.
        val issued = SemanticsMatcher("issued invitation code") { node ->
            node.config.getOrElse(SemanticsProperties.Text) { emptyList() }
                .any { INVITE_CODE.matches(it.text) }
        }
        val code = waitForNode(issued).performScrollTo().assertIsDisplayed()
            .fetchSemanticsNode().config[SemanticsProperties.Text].single().text
        compose.onNodeWithTag("hibi-dialog-dismiss").performScrollTo().performClick()
        switchBrowserAccount(signedIn = true)

        signIn(ineligible, allowed = false)
        stage = "checking a denied recipient cannot reach invitations"
        assertSignedOut()
        switchBrowserAccount(signedIn = false)

        signIn(recipient, allowed = true)
        stage = "checking the new recipient starts without memberships"
        verifySectionSelection(null)
        waitForNode(hasText(EMPTY_SPACES)).assertExists()
        stage = "entering the share code"
        openSpaceAction("join")
        enterInSpaces("hibi-invite-code", code)
        stage = "checking no membership before confirmation"
        compose.onNodeWithTag("hibi-current-space").assertDoesNotExist()
        stage = "confirming the invitation"
        clickInSpaces("Confirm acceptance")
        verifySectionSelection(shared)
        stage = "checking the accepted space identifier"
        check(membershipTag(shared) == sharedTag)
        stage = "reading the shared cart in English"
        readSharedShoppingItems()

        stage = "creating the recipient private space"
        createSpace(privateSpace)
        val privateTag = membershipTag(privateSpace)
        check(privateTag != sharedTag)
        stage = "checking shared space selection in the section"
        selectSpace(sharedTag, shared)
        verifySectionSelection(shared)
        stage = "checking switched private space selection in the section"
        selectSpace(privateTag, privateSpace)

        stage = "leaving as the invited member"
        selectSpace(sharedTag, shared)
        leaveSelectedSpace()
        verifySectionSelection(null)
        check(membershipTag(privateSpace, missing = sharedTag) == privateTag)
        switchBrowserAccount(signedIn = true)

        signIn(creator, allowed = true)
        stage = "leaving as the last member"
        verifySectionSelection(shared)
        check(membershipTag(shared, missing = privateTag) == sharedTag)
        leaveSelectedSpace()
        verifySectionSelection(null)
        waitForNode(hasText(EMPTY_SPACES)).assertExists()
    }

    private fun addSharedShoppingItems() {
        fun tap(tag: String, scroll: Boolean = false) {
            val node = waitForNode(hasTestTag(tag))
            if (scroll) node.performScrollTo()
            node.performClick()
        }
        fun selectLanguage(locale: String) {
            tap("hibi-account")
            tap("hibi-open-language")
            tap("hibi-language-$locale")
        }
        fun startItem(name: String) {
            tap("hibi-shopping-actions-toggle")
            tap("hibi-shopping-add-item")
            enterInSpaces("hibi-shopping-item-name", name)
        }
        selectLanguage("it")
        tap("hibi-shopping-actions-toggle")
        tap("hibi-shopping-new-cart")
        enterInSpaces("hibi-shopping-cart-name", "Spesa condivisa")
        tap("hibi-shopping-submit", scroll = true)
        waitForNode(hasText("Spesa condivisa")).performScrollTo().performClick()
        startItem("Pane integrale")
        tap("hibi-shopping-suggestion-wholegrain-bread", scroll = true)
        enterInSpaces("hibi-shopping-item-quantity", "500 g")
        enterInSpaces("hibi-shopping-item-note", "Ben cotto")
        tap("hibi-shopping-submit", scroll = true)
        waitForNode(hasText("Pane integrale") and hasText("Ben cotto")).assertIsDisplayed()
        startItem("Focaccia")
        tap("hibi-shopping-use-manual", scroll = true)
        enterInSpaces("hibi-shopping-item-quantity", "2 fette")
        tap("hibi-shopping-submit", scroll = true)
        waitForNode(hasText("Focaccia") and hasText("2 fette")).assertIsDisplayed()
        selectLanguage("en")
    }

    private fun readSharedShoppingItems() {
        waitForNode(hasText("Spesa condivisa")).performScrollTo().performClick()
        fun verifyIcon(row: SemanticsMatcher, visible: Boolean) {
            val tag = waitForNode(row).performScrollTo().assertIsDisplayed().fetchSemanticsNode()
                .config[SemanticsProperties.TestTag]
            check(tag.startsWith("hibi-shopping-item-"))
            val icon = compose.onNodeWithTag("hibi-shopping-item-icon-${tag.removePrefix("hibi-shopping-item-")}",
                useUnmergedTree = true)
            if (visible) icon.assertIsDisplayed() else icon.assertDoesNotExist()
        }
        verifyIcon(hasText("Wholegrain bread") and hasText("Original: Pane integrale") and hasText("500 g") and hasText("Ben cotto"), true)
        verifyIcon(hasText("Focaccia") and hasText("2 fette"), false)
    }

    @Test fun restoreAndRenewConcurrently() = fixtureCheck("concurrent") {
        synchronizeCompose = true
        stage = "restoring the protected space after process death"
        launchHibi()
        assertProtectedSpaceDisplayed()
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
                    List(2) {
                        async(start = CoroutineStart.UNDISPATCHED) { HibiSession.requestApi(HibiApiRequest.spaces()) }
                    }.awaitAll()
                }
            }
        }
        for (result in results) {
            val spaces = result.getJSONArray("spaces")
            check(spaces.length() == 1 && spaces.getJSONObject(0).getString("name") == AUTHORIZED_SPACE)
        }
    }

    @Test fun restoreAgain() = fixtureCheck("restored") {
        synchronizeCompose = true
        stage = "restoring the protected space with the replacement credential"
        launchHibi()
        assertProtectedSpaceDisplayed()
    }

    @Test fun restoreRejected() = fixtureCheck("reauthenticate") {
        stage = "requiring sign in after renewal denial"
        launchHibi()
        appText("Session denied. Sign in again.", 15_000)
        appText("Sign in")
        check(device.currentPackageName == app)
        assertSignedOut()
    }

    private fun fixtureOnly() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("hibiIsolatedFixture") == "true")
        check(app == "io.calcifer.hibi.demo.fixture")
    }

    private fun fixtureCheck(result: String, checkOutcome: () -> Unit) {
        fixtureOnly()
        try {
            stage = "opening Hibi with the pinned English locale"
            val locales = checkNotNull(context.getSystemService(LocaleManager::class.java)).applicationLocales
            check(locales.toLanguageTags() == "en")
            stage = "reading fixture input"
            checkOutcome()
            instrumentation.sendStatus(Activity.RESULT_OK, Bundle().apply { putString("hibiResult", result) })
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

    private fun assertProtectedSpaceDisplayed() {
        waitForNode(hasTestTag("hibi-current-space") and hasText(AUTHORIZED_SPACE)).assertIsDisplayed()
    }

    private fun flow(allowed: Boolean) = fixtureCheck(if (allowed) "authorized" else "denied") {
        synchronizeCompose = allowed
        signIn(readFixtureInputs(1).single(), allowed)
        if (allowed) {
            stage = "checking the protected empty membership list"
            waitForNode(hasText("Create a space") and isEnabled()).assertIsDisplayed().performClick()
            stage = "creating and displaying a protected space"
            createSpace(AUTHORIZED_SPACE)
            assertProtectedSpaceDisplayed()
            stage = "opening the fixture Shopping cart"
            waitForNode(hasText("No carts yet")).assertIsDisplayed()
            compose.onNodeWithTag("hibi-shopping-actions-toggle").performClick()
            compose.onNodeWithTag("hibi-shopping-new-cart").performClick()
            enterInSpaces("hibi-shopping-cart-name", "Fixture market")
            compose.onNodeWithTag("hibi-shopping-submit").performClick()
            waitForNode(hasText("Fixture market")).performClick()
            stage = "changing the app language without leaving Shopping"
            verifyLanguagePicker()
        } else {
            stage = "checking denied sign in cannot reach spaces"
            assertSignedOut()
        }
        stage = "capturing only the Hibi result screen"
        check(device.currentPackageName == app)
        captureHibiWindow()
    }

    private fun verifyLanguagePicker() {
        val activity = checkNotNull(activityAt(Stage.RESUMED))
        val manager = checkNotNull(context.getSystemService(LocaleManager::class.java))
        val original = manager.applicationLocales
        val system = manager.systemLocales
        val systemLanguage = selectHibiLocale(emptyList(), List(system.size(), system::get))
        fun openLanguage(title: String) {
            compose.onNodeWithTag("hibi-account").performClick()
            waitForNode(hasTestTag("hibi-open-language") and (hasContentDescription(title) or hasText(title)))
                .assertIsDisplayed().performClick()
        }
        fun assertOpenCart(italian: Boolean) {
            waitForNode(hasText(if (italian) "Questo carrello è vuoto." else "This cart is empty.")).assertIsDisplayed()
            waitForNode(hasText("Fixture market") and SemanticsMatcher.expectValue(
                SemanticsProperties.StateDescription, if (italian) "Aperto" else "Expanded",
            )).assertIsDisplayed()
            assertProtectedSpaceDisplayed()
            check(activityAt(Stage.RESUMED) === activity && manager.systemLocales == system)
        }
        try {
            assertOpenCart(false)
            openLanguage("Language")
            compose.onNodeWithTag("hibi-language-en").assertIsSelected()
            compose.onNodeWithTag("hibi-language-it").performClick()
            assertOpenCart(true)
            check(manager.applicationLocales.toLanguageTags() == "it")
            openLanguage("Lingua")
            compose.onNodeWithTag("hibi-language-it").assertIsSelected()
            compose.onNodeWithTag("hibi-dialog-dismiss").performClick()
            check(manager.applicationLocales.toLanguageTags() == "it")
            openLanguage("Lingua")
            compose.onNodeWithTag("hibi-language-system").performClick()
            assertOpenCart(systemLanguage == "it")
            check(manager.applicationLocales.isEmpty)
            openLanguage(if (systemLanguage == "it") "Lingua" else "Language")
            compose.onNodeWithTag("hibi-language-system").assertIsSelected()
            compose.onNodeWithTag("hibi-language-en").performClick()
            assertOpenCart(false)
            check(manager.applicationLocales.toLanguageTags() == "en")
        } finally {
            if (manager.applicationLocales != original) instrumentation.runOnMainSync { manager.applicationLocales = original }
        }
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
        val config = Configurator.getInstance()
        val previousIdleTimeout = config.waitForIdleTimeout
        val result = try {
            // Chrome emits accessibility events during navigation. Don't let a single
            // lookup wait for ten seconds of quiet before inspecting the consent page.
            config.waitForIdleTimeout = 500
            device.setCompressedLayoutHierarchy(false)
            waitForCallback()
        } finally {
            config.waitForIdleTimeout = previousIdleTimeout
        }
        stage = when (result) {
            "Sign-in failed" -> "exchanging or validating the returned tokens"
            "Sign-in canceled" -> "returning from the browser without a callback"
            "Invalid sign-in response" -> "validating callback state"
            else -> "checking authorization outcome"
        }
        check(result == (if (allowed) ACCOUNT else "Access denied") && device.currentPackageName == app)
    }

    private fun assertSignedOut() {
        appText("Sign in")
        check(findAccountButton() == null)
        check(!device.hasObject(By.pkg(app).text("Choose space")))
        check(!device.hasObject(By.pkg(app).text("Create a space")))
        check(!device.hasObject(By.pkg(app).text(AUTHORIZED_SPACE)))
    }

    private fun switchBrowserAccount(signedIn: Boolean) {
        if (signedIn) {
            stage = "signing out of Hibi"
            compose.onNodeWithTag("hibi-account").performClick()
            compose.onNodeWithTag("hibi-sign-out").assertIsDisplayed().performClick()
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
        compose.waitUntil(timeoutMillis = 15_000) {
            compose.onAllNodes(matcher).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
    }

    private fun openSpaceAction(action: String) {
        compose.onNodeWithTag("hibi-space-picker").performClick()
        waitForNode(hasTestTag("hibi-space-$action")).assertIsDisplayed().performClick()
    }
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
        openSpaceAction("create")
        enterInSpaces("hibi-space-name", name)
        clickInSpaces("Create space")
        verifySectionSelection(name)
    }

    private fun membershipTag(name: String, missing: String? = null): String {
        val picker = compose.onNodeWithTag("hibi-space-picker")
        picker.performClick()
        val membership = SemanticsMatcher("wheel membership") {
            it.config.getOrElse(SemanticsProperties.TestTag) { "" }.startsWith("hibi-space-")
        }
        val tag = waitForNode((hasText(name) or hasContentDescription(name)) and membership).assertIsDisplayed().fetchSemanticsNode()
            .config[SemanticsProperties.TestTag]
        missing?.let { compose.onNodeWithTag(it).assertDoesNotExist() }
        picker.performClick()
        return tag
    }

    private fun selectSpace(tag: String, name: String) {
        compose.onNodeWithTag("hibi-space-picker").performClick()
        compose.onNodeWithTag(tag).assertIsDisplayed().performClick()
        verifySectionSelection(name)
    }

    private fun verifySectionSelection(name: String?) {
        val tag = if (name == null) "hibi-space-picker" else "hibi-current-space"
        waitForNode(hasTestTag(tag) and hasText(name ?: "Choose space")).assertIsDisplayed()
    }

    private fun leaveSelectedSpace() {
        openSpaceAction("leave")
        clickInSpaces("Confirm leave")
    }

    private fun waitForCallback(): String {
        val result = By.pkg(app).text(Pattern.compile(
            "Access denied|Sign-in failed|Sign-in canceled|Invalid sign-in response",
        ))
        val heading = By.pkg(CHROME).text("Approve offline access")
        val permissions = By.pkg(CHROME).text("Requested permissions")
        val webPage = By.pkg(CHROME).clazz("android.webkit.WebView")
        val allowText = By.pkg(CHROME).text("Allow offline access")
        val allowDescription = By.pkg(CHROME).desc("Allow offline access")
        val passwordPrompt = By.pkg(CHROME).text(Pattern.compile("(?i)^save password(?: to .*)?\\??$"))
        val activeKeyboard = By.pkg("com.google.android.inputmethod.latin")
        val deadline = SystemClock.elapsedRealtime() + 40_000
        var approved = false
        var sawConsent = false
        var lastScroll = SystemClock.elapsedRealtime()
        var scrolledForApproval = false
        while (SystemClock.elapsedRealtime() < deadline) {
            val foreground = device.currentPackageName
            if (foreground == app) {
                if (synchronizeCompose) compose.waitForIdle()
                if (findAccountButton() != null) return ACCOUNT
                device.findObject(result)?.let { return it.text }
            }
            if (!approved && foreground == CHROME) {
                if (!sawConsent && (device.hasObject(heading) || device.hasObject(permissions))) {
                    sawConsent = true
                    stage = "waiting for offline approval button"
                }
                val allow = device.findObject(allowText) ?: device.findObject(allowDescription)
                // The fixture configures Chrome not to show this prompt. Back can navigate away
                // from the real consent page instead of dismissing the prompt.
                if (device.hasObject(passwordPrompt)) {
                    stage = "unexpected Chrome password prompt in isolated fixture"
                    error("Fixture Chrome showed its password prompt")
                }
                if (allow != null) {
                    stage = "approving offline access"
                    allow.click()
                    approved = true
                    stage = "waiting for Hibi callback after offline approval"
                } else if (SystemClock.elapsedRealtime() - lastScroll >= 1_000 &&
                    !device.hasObject(activeKeyboard) && !showsChromeCertError()) {
                    val bounds = device.findObject(webPage)?.visibleBounds
                    if (bounds != null && bounds.height() >= 200) {
                        // The page can be scrolled below its heading. Scroll the document,
                        // then advance keyboard focus if Chrome has not exposed the button.
                        if (scrolledForApproval) device.pressKeyCode(KeyEvent.KEYCODE_TAB)
                        else {
                            val x = bounds.centerX()
                            device.swipe(x, bounds.bottom - bounds.height() / 4, x, bounds.top + bounds.height() / 4, 20)
                            scrolledForApproval = true
                        }
                    }
                    lastScroll = SystemClock.elapsedRealtime()
                }
            }
            SystemClock.sleep(150)
        }
        stage = when {
            device.currentPackageName == app -> "callback timed out with Hibi foreground and no sign-in result"
            device.currentPackageName != CHROME -> "callback timed out with neither Chrome nor Hibi foreground"
            showsChromeCertError() -> "Chrome showed a certificate error before callback"
            approved -> "waiting for Hibi callback after offline approval"
            sawConsent && device.hasObject(activeKeyboard) -> "offline approval timed out with the keyboard visible"
            sawConsent && device.findObject(webPage)?.visibleBounds?.height()?.let { it >= 200 } != true ->
                "offline approval timed out without a usable Chrome web viewport"
            sawConsent -> "offline approval button was not exposed in the Chrome web viewport"
            device.hasObject(activeKeyboard) -> "callback timed out with Chrome and the keyboard visible"
            else -> "callback timed out with Chrome foreground and no offline approval visible"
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

    private fun findAccountButton(): UiObject2? =
        device.findObject(By.pkg(app).text(ACCOUNT)) ?: device.findObject(By.pkg(app).desc(ACCOUNT))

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

    private fun showsChromeCertError(): Boolean = device.hasObject(By.pkg(CHROME).text("Your connection is not private")) ||
        device.hasObject(By.pkg(CHROME).textStartsWith("NET::ERR_CERT_"))

    private fun loginFields(): List<UiObject2> {
        val end = SystemClock.elapsedRealtime() + 40_000
        val consent = listOf("Use without an account", "Continue without an account", "No thanks",
            "Accept & continue", "Got it", "Continue")
        var sawChromeSetup = false
        var sawEditableField = false
        while (SystemClock.elapsedRealtime() < end) {
            val fields = device.findObjects(By.pkg(CHROME).clazz("android.widget.EditText"))
                .filter { it.resourceName != "$CHROME:id/url_bar" }
            if (fields.size == 2) return fields
            sawEditableField = sawEditableField || fields.isNotEmpty()
            consent.firstNotNullOfOrNull { device.findObject(By.pkg(CHROME).text(it)) }?.let {
                sawChromeSetup = true
                it.click()
            }
            SystemClock.sleep(350)
        }
        // Only report fixed categories. Never record browser text, the UI tree or the current URL.
        stage = when {
            device.currentPackageName == app -> "login timed out with Hibi foreground"
            device.currentPackageName != CHROME -> "login timed out with neither Chrome nor Hibi foreground"
            showsChromeCertError() -> "Chrome showed a certificate error at login"
            sawChromeSetup -> "Chrome setup appeared but the login form was not found"
            sawEditableField -> "Chrome exposed editable fields but not the expected login form"
            else -> "login timed out with Chrome foreground and no login fields"
        }
        error("issuer login form unavailable")
    }

    private companion object {
        const val CHROME = "com.android.chrome"
        const val ACCOUNT = "Account"
        const val NEW_CATALOG_SIGN_IN = "Sign in to fixture Hibi"
        const val AUTHORIZED_SPACE = "Fixture protected space"
        const val EMPTY_SPACES = "Make a space for what matters"
        val INVITE_CODE = Regex("[a-f0-9]{48}")
    }
}
