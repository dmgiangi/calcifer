package io.calcifer.hibi.demo

import android.app.LocaleManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.AdaptiveIconDrawable
import android.net.Uri
import android.os.LocaleList
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HibiSpacesTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val config = HibiEndpoints("https://issuer.example.test", "https://api.example.test", "fixture:/callback")
    private val api = SpacesApi()
    private var auth = HibiAuth(config, api, { 10_000L }, worker = Dispatchers.Unconfined)
    private val navigation = TestHibiNavigationStore()
    private var browser: Uri? = null
    private var shared: String? = null

    private fun showScreen(
        fontScale: Float? = null, themePreference: HibiThemePreference? = null,
        layoutDirection: LayoutDirection? = null, asyncTransport: Boolean = false,
        systemDark: (() -> Boolean)? = null, shoppingLocale: MutableState<String>? = null, shoppingSeed: ByteArray? = null,
        allowDeletion: Boolean = false, beforeSignIn: () -> Unit = {},
    ): StateRestorationTester {
        val shoppingCatalog = if (shoppingSeed != null) HibiShoppingCatalogUpdates(null, shoppingSeed::inputStream, null)
            else shoppingLocale?.let { hibiShoppingCatalog(compose.activity, useNetwork = false) }
        if (asyncTransport || allowDeletion) {
            auth = HibiAuth(config, api, { 10_000L }, worker = if (asyncTransport) Dispatchers.IO else Dispatchers.Unconfined,
                canDeleteAccount = allowDeletion)
        }
        // MainActivity has already installed its content; replace it just as HibiAuthTest does.
        val contentRule = object : ComposeContentTestRule by compose {
            override fun setContent(composable: @Composable () -> Unit) {
                compose.runOnIdle { compose.activity.setContent(content = composable) }
            }
        }
        val tester = StateRestorationTester(contentRule)
        tester.setContent {
            val density = LocalDensity.current
            val configuration = LocalConfiguration.current
            val override = systemDark?.let {
                Configuration(configuration).apply {
                    val nightMode = if (it()) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                    uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightMode
                }
            }
            CompositionLocalProvider(
                LocalDensity provides if (fontScale == null) density else Density(density.density, fontScale),
                LocalLayoutDirection provides (layoutDirection ?: LocalLayoutDirection.current),
                LocalConfiguration provides (override ?: configuration),
                LocalHibiShoppingCatalog provides shoppingCatalog,
                LocalHibiCatalog provides shoppingLocale?.let { locale -> { HibiBundledCatalogs.get(compose.activity, locale.value) } },
            ) {
                HibiScreen(auth, shareInvite = { shared = it }, navigation = navigation,
                    themePreference = themePreference) { browser = it }
            }
        }
        beforeSignIn()
        signIn(if (shoppingLocale?.value == "it") "Accedi" else "Sign in")
        return tester
    }

    private fun signIn(label: String = "Sign in") {
        compose.runOnIdle { browser = null }
        compose.onNodeWithText(label).performClick()
        compose.waitUntil(timeoutMillis = 5_000) { compose.runOnIdle { browser != null } }
        compose.runOnIdle {
            val state = requireNotNull(browser).getQueryParameter("state")
            val callback = Uri.parse("${config.callback}?code=fixture&state=$state")
            assertTrue(auth.callback(callback))
        }
    }

    private fun picker() = compose.onNodeWithTag("hibi-space-picker")

    private fun waitForNode(matcher: SemanticsMatcher) = compose.onNode(matcher).also {
        compose.waitUntil(timeoutMillis = 5_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().size == 1 }
    }

    private fun assertPicker(label: String) {
        val tag = if (label == "Choose space") "hibi-space-picker" else "hibi-current-space"
        waitForNode(hasTestTag(tag) and hasText(label)).assertIsDisplayed()
        picker().assertIsDisplayed()
    }

    private fun openSpaces(action: String) {
        picker().performClick()
        compose.onNodeWithTag("hibi-space-$action").assertIsDisplayed().performClick()
    }
    private fun closeDialog() { compose.onNodeWithTag("hibi-dialog-dismiss").performScrollTo().performClick() }
    private fun click(text: String) { compose.onNodeWithText(text).performScrollTo().performClick() }
    private fun select(id: String) { compose.onNodeWithTag("hibi-space-$id").assertIsDisplayed().performClick() }
    private fun show(text: String) { compose.onNodeWithText(text).performScrollTo().assertIsDisplayed() }
    private fun enter(tag: String, text: String) {
        compose.onNodeWithTag(tag).performScrollTo().performSemanticsAction(SemanticsActions.SetText) {
            check(it(AnnotatedString(text)))
        }
    }

    private fun selectManualItem() = compose.onNodeWithTag("hibi-shopping-use-manual").performScrollTo().performClick()

    private val shoppingRefreshAvailable = hasTestTag("hibi-current-section") and
        SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions)

    private fun refreshShoppingViaAccessibility() {
        val heading = waitForNode(shoppingRefreshAvailable).assertIsDisplayed().fetchSemanticsNode()
        val refresh = heading.config[SemanticsActions.CustomActions].single { it.label == "Refresh shopping" }
        compose.runOnIdle { assertTrue(refresh.action()) }
    }

    private fun pullShoppingRefresh() = pullRefresh(compose.onNodeWithTag("hibi-content-refresh"))

    private fun pullRefresh(target: SemanticsNodeInteraction) = target.assertIsDisplayed().performTouchInput {
        swipe(start = Offset(width * 0.6f, height * 0.1f), end = Offset(width * 0.6f, height * 0.85f))
    }

    private fun refreshIndicator() = compose.onNodeWithTag("hibi-refresh-indicator")

    private fun tapDialogRefresh() {
        compose.onNode(hasTestTag("hibi-dialog-refresh") and hasAnyAncestor(isDialog()))
            .performScrollTo().assertTextEquals("Refresh").assertIsDisplayed().performClick()
    }

    @Test fun captureNativeSignInAndSpaceManagement() {
        api.memberships[A] = "Coppia"
        navigation.write(ACCOUNT_1, HibiDestination(HibiSection.NOTES, A))
        val screen = compose.activity.windowManager.maximumWindowMetrics.bounds
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        showScreen {
            compose.onNodeWithText("Sign in").assertIsDisplayed()
            compose.onNodeWithText("Sign-in opens in your browser.").assertIsDisplayed()
            device.waitForIdle(2_000)
            captureVerificationImage("hibi-themed-sign-in", screen)
        }
        assertPicker("Coppia")
        compose.onNodeWithTag("hibi-current-section").assertTextEquals("Notes")
        device.waitForIdle(2_000)
        captureVerificationImage("hibi-themed-notes", screen)
        openSpaces("join")
        compose.onNodeWithContentDescription("Invitation code").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Confirm acceptance").performScrollTo().assertIsNotEnabled()
        device.waitForIdle(2_000)
        captureVerificationImage("hibi-themed-spaces", screen)
        closeDialog()
        assertPicker("Coppia")
        compose.onNodeWithTag("hibi-current-section").assertTextEquals("Notes")
    }

    @Test fun shoppingExpandsInlineAndCanOverrideTheDefaultCart() {
        api.memberships[A] = "Garden"
        api.memberships[B] = "Kitchen"
        api.shoppingFixture = true
        navigation.write(ACCOUNT_1, HibiDestination(HibiSection.SHOPPING, A))
        showScreen()
        assertPicker("Garden")

        val firstCart = compose.onNodeWithTag("hibi-shopping-cart-$CART_A")
        val secondCart = compose.onNodeWithTag("hibi-shopping-cart-$CART_B")
        val firstItem = compose.onNodeWithTag("hibi-shopping-item-$ITEM_A")
        firstCart.assertIsDisplayed()
        secondCart.assertIsDisplayed()
        firstItem.assertDoesNotExist()
        firstCart.performClick()
        firstItem.assertIsDisplayed()
        val screen = compose.activity.windowManager.maximumWindowMetrics.bounds
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        device.waitForIdle(2_000)
        captureVerificationImage("shopping-accordion", screen)
        secondCart.performScrollTo().performClick()
        firstItem.assertDoesNotExist()
        firstCart.assertExists()

        compose.onNodeWithTag("hibi-shopping-actions-toggle").performClick()
        compose.onNodeWithTag("hibi-shopping-add-item").assertIsDisplayed()
        device.waitForIdle(2_000)
        captureVerificationImage("shopping-actions", screen)
        compose.onNodeWithTag("hibi-shopping-add-item").performClick()
        val destination = compose.onNodeWithTag("hibi-shopping-cart-destination")
        destination.assertTextEquals("Cart: Esselunga").performClick()
        compose.onNodeWithTag("hibi-shopping-choose-$CART_B").performScrollTo().performClick()
        enter("hibi-shopping-item-name", "Coffee")
        selectManualItem()
        compose.onNodeWithTag("hibi-shopping-submit").performScrollTo().performClick()
        compose.onNodeWithTag("hibi-shopping-item-$ITEM_B").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertEquals(CART_B, api.addedTo) }

        picker().performClick()
        compose.onNodeWithTag("hibi-space-$B").performClick()
        assertPicker("Kitchen")
        firstCart.assertDoesNotExist()
        secondCart.assertDoesNotExist()
        compose.onNodeWithTag("hibi-shopping-item-$ITEM_B").assertDoesNotExist()
    }

    @Test fun shoppingRefreshesWhenAndroidSwipeStartsOnThePageTitle() {
        assertAndroidSwipeRefreshes("hibi-current-section")
    }

    @Test fun shoppingRefreshesWhenAndroidSwipeStartsOnACartHeader() {
        assertAndroidSwipeRefreshes("hibi-shopping-cart-$CART_A")
    }

    @Test fun shoppingRefreshesWhenAndroidSwipeStartsInTheBlankListArea() {
        assertAndroidSwipeRefreshes("hibi-content-refresh", startHeight = 0.55f)
    }

    private fun assertAndroidSwipeRefreshes(startTag: String, startHeight: Float = 0.5f) {
        api.memberships[A] = "Garden"
        api.shoppingFixture = true
        showScreen()
        assertPicker("Garden")
        compose.onNodeWithTag("hibi-current-section").assertTextEquals("Shopping")
        val shoppingReads = api.shoppingReads.get()
        compose.runOnIdle {
            api.memberships[A] = "Orchard"
            api.firstItemName = "Burrata"
        }
        val coordinates = compose.onNodeWithTag(startTag).assertIsDisplayed().fetchSemanticsNode().layoutInfo.coordinates
        val origin = compose.runOnIdle {
            coordinates.positionOnScreen() + Offset(coordinates.size.width / 2f, coordinates.size.height * startHeight)
        }
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        fun swipeDown(distance: Int) {
            val x = origin.x.roundToInt()
            val y = origin.y.roundToInt()
            assertTrue(device.swipe(x, y, x, y + with(compose.density) { distance.dp.roundToPx() }, 20))
        }
        swipeDown(32)
        compose.runOnIdle { assertEquals(shoppingReads, api.shoppingReads.get()) }
        swipeDown(115)
        waitForNode(hasText("Orchard")).assertIsDisplayed()
        assertEquals(shoppingReads + 1, api.shoppingReads.get())
        compose.onNodeWithTag("hibi-shopping-cart-$CART_A").performClick()
        compose.onNodeWithText("Burrata").assertIsDisplayed()
    }

    @Test fun shoppingPullKeepsTheOpenCartAndCoalescesOverlappingRefreshes() {
        api.memberships[A] = "Garden"
        api.shoppingFixture = true
        showScreen(asyncTransport = true)
        assertPicker("Garden")
        waitForNode(hasTestTag("hibi-shopping-cart-$CART_A")).performClick()
        compose.onNodeWithText("Mozzarella").assertIsDisplayed()
        val membershipReads = api.membershipReads.get()
        val shoppingReads = api.shoppingReads.get()

        api.firstItemName = "Burrata"
        val held = api.holdNextShoppingRead()
        try {
            pullShoppingRefresh()
            held.awaitStarted()
            refreshIndicator().assertTextEquals("Refreshing…").assertIsDisplayed()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
            compose.onNodeWithText("Mozzarella").assertIsDisplayed()
            compose.onNodeWithText("Burrata").assertDoesNotExist()

            pullShoppingRefresh()
            compose.onNode(shoppingRefreshAvailable).assertDoesNotExist()
            refreshIndicator().assertIsDisplayed()
            assertEquals(membershipReads + 1, api.membershipReads.get())
            assertEquals(shoppingReads + 1, api.shoppingReads.get())
        } finally {
            held.release()
        }
        waitForNode(hasText("Burrata")).assertIsDisplayed()
        refreshIndicator().assertDoesNotExist()
        assertEquals(membershipReads + 1, api.membershipReads.get())
        assertEquals(shoppingReads + 1, api.shoppingReads.get())
    }

    @Test fun emptyShoppingReloadsWithPullAndWithTheAccessibilityAction() {
        api.memberships[A] = "Garden"
        showScreen()
        assertPicker("Garden")
        val empty = compose.onNodeWithText("No carts yet").assertIsDisplayed()
        val firstCart = compose.onNodeWithTag("hibi-shopping-cart-$CART_A")
        val membershipReads = api.membershipReads.get()
        val shoppingReads = api.shoppingReads.get()

        compose.runOnIdle {
            api.memberships[A] = "Orchard"
            api.shoppingFixture = true
        }
        pullShoppingRefresh()
        assertPicker("Orchard")
        firstCart.assertIsDisplayed()
        empty.assertDoesNotExist()

        compose.runOnIdle {
            api.memberships[A] = "Garden"
            api.shoppingFixture = false
        }
        refreshShoppingViaAccessibility()
        assertPicker("Garden")
        empty.assertIsDisplayed()
        firstCart.assertDoesNotExist()
        refreshIndicator().assertDoesNotExist()
        assertEquals(membershipReads + 2, api.membershipReads.get())
        assertEquals(shoppingReads + 2, api.shoppingReads.get())
    }

    @Test fun shoppingPullHidesTheOldCartsWhenMembershipIsLost() {
        api.memberships[A] = "Garden"
        api.shoppingFixture = true
        showScreen()
        assertPicker("Garden")
        val cart = compose.onNodeWithTag("hibi-shopping-cart-$CART_A").assertIsDisplayed()
        cart.performClick()
        val item = compose.onNodeWithTag("hibi-shopping-item-$ITEM_A").assertIsDisplayed()
        val membershipReads = api.membershipReads.get()
        val shoppingReads = api.shoppingReads.get()

        compose.runOnIdle { api.memberships.remove(A) }
        pullShoppingRefresh()
        assertPicker("Choose space")
        cart.assertDoesNotExist()
        item.assertDoesNotExist()
        refreshIndicator().assertDoesNotExist()
        assertEquals(membershipReads + 1, api.membershipReads.get())
        assertEquals(shoppingReads, api.shoppingReads.get())
    }

    @Test fun shoppingRefreshFailureKeepsTheOpenCartAndOffersRetry() {
        api.memberships[A] = "Garden"
        api.shoppingFixture = true
        showScreen()
        assertPicker("Garden")
        compose.onNodeWithTag("hibi-shopping-cart-$CART_A").performClick()
        val item = compose.onNodeWithTag("hibi-shopping-item-$ITEM_A")
        val shoppingReads = api.shoppingReads.get()

        compose.runOnIdle { api.failShoppingLoad = true }
        pullShoppingRefresh()
        val retry = compose.onNodeWithTag("hibi-shopping-refresh").assertTextEquals("Retry").assertIsDisplayed()
        item.assertIsDisplayed()
        refreshIndicator().assertDoesNotExist()
        assertEquals(shoppingReads + 1, api.shoppingReads.get())

        compose.runOnIdle {
            api.firstItemName = "Burrata"
            api.failShoppingLoad = false
        }
        retry.performClick()
        compose.onNodeWithText("Burrata").assertIsDisplayed()
        retry.assertDoesNotExist()
        assertEquals(shoppingReads + 2, api.shoppingReads.get())
    }

    @Test fun shoppingDiscardsARefreshThatCompletesAfterSignOut() {
        api.memberships[A] = "Garden"
        api.shoppingFixture = true
        showScreen(asyncTransport = true)
        assertPicker("Garden")
        val cart = waitForNode(hasTestTag("hibi-shopping-cart-$CART_A"))

        val held = api.holdNextShoppingRead()
        try {
            refreshShoppingViaAccessibility()
            held.awaitStarted()
            refreshIndicator().assertIsDisplayed()
            compose.onNodeWithTag("hibi-account").performClick()
            compose.onNodeWithTag("hibi-sign-out").performClick()
            compose.onNodeWithText("Sign in").assertIsDisplayed()
            refreshIndicator().assertDoesNotExist()
            signIn()
            assertPicker("Choose space")
            cart.assertDoesNotExist()
        } finally {
            held.release()
        }
        held.awaitReleased()
        assertPicker("Choose space")
        cart.assertDoesNotExist()
        refreshIndicator().assertDoesNotExist()
        compose.runOnIdle { assertEquals(ACCOUNT_2, auth.spaces?.view?.accountId) }
    }

    @Test fun addingWithoutAnExpandedCartPreselectsTheOldestCart() {
        api.memberships[A] = "Garden"
        api.shoppingFixture = true
        showScreen()
        assertPicker("Garden")

        compose.onNodeWithTag("hibi-shopping-actions-toggle").performClick()
        compose.onNodeWithTag("hibi-shopping-add-item").performClick()
        compose.onNodeWithTag("hibi-shopping-cart-destination").assertTextEquals("Cart: Esselunga")
        enter("hibi-shopping-item-name", "Coffee")
        selectManualItem()
        compose.onNodeWithTag("hibi-shopping-submit").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(CART_A, api.addedTo) }
    }

    @Test fun changingTheCartKeepsTheDraftAndOpenAccordion() {
        api.memberships[A] = "Garden"
        api.shoppingFixture = true
        showScreen()
        assertPicker("Garden")
        compose.onNodeWithTag("hibi-shopping-cart-$CART_A").performClick()
        compose.onNodeWithTag("hibi-shopping-actions-toggle").performClick()
        compose.onNodeWithTag("hibi-shopping-add-item").performClick()
        val destination = compose.onNodeWithTag("hibi-shopping-cart-destination")
        destination.assertTextEquals("Cart: Esselunga")
        enter("hibi-shopping-item-name", "Coffee")
        destination.performScrollTo().performClick()
        val alternate = compose.onNodeWithTag("hibi-shopping-choose-$CART_B").performScrollTo().assertIsDisplayed()
        val minTouch = with(compose.density) { 48.dp.roundToPx() }.toFloat()
        val choiceBounds = alternate.fetchSemanticsNode().boundsInRoot
        assertTrue(choiceBounds.width >= minTouch && choiceBounds.height >= minTouch)
        val screen = compose.activity.windowManager.maximumWindowMetrics.bounds
        UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).waitForIdle(2_000)
        captureVerificationImage("hibi-shopping-cart-picker", screen)
        alternate.performClick()
        destination.assertTextEquals("Cart: Amazon")
        selectManualItem()
        compose.onNodeWithTag("hibi-shopping-submit").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(CART_B, api.addedTo)
            assertEquals("Coffee", api.addedName)
        }
        compose.onNodeWithTag("hibi-shopping-item-$ITEM_A").assertIsDisplayed()
        compose.onNodeWithTag("hibi-shopping-item-$ITEM_B").assertDoesNotExist()
        compose.onNodeWithTag("hibi-shopping-added").assertTextEquals("Added to Amazon")
        openSpaces("join")
        closeDialog()
        compose.onNodeWithTag("hibi-shopping-item-$ITEM_A").assertIsDisplayed()
    }

    @Test fun addItemRefreshKeepsTheDraftButRequiresAReplacementForAMissingCart() {
        api.memberships[A] = "Garden"
        api.shoppingFixture = true
        showScreen()
        assertPicker("Garden")
        compose.onNodeWithTag("hibi-shopping-cart-$CART_A").performClick()
        compose.onNodeWithTag("hibi-shopping-actions-toggle").performClick()
        compose.onNodeWithTag("hibi-shopping-add-item").performClick()
        val destination = compose.onNodeWithTag("hibi-shopping-cart-destination").assertTextEquals("Cart: Esselunga")
        enter("hibi-shopping-item-name", "Coffee")
        selectManualItem()
        val draft = listOf("quantity" to "2 bags", "note" to "Decaf")
        draft.forEach { (field, value) -> enter("hibi-shopping-item-$field", value) }
        compose.onNodeWithTag("hibi-dialog-refresh").assertDoesNotExist()
        val heading = compose.onNode(hasText("Quantity") and hasAnyAncestor(isDialog())).fetchSemanticsNode()
        assertEquals(listOf("Refresh"), heading.config[SemanticsActions.CustomActions].map { it.label })
        val shoppingReads = api.shoppingReads.get()
        val membershipReads = api.membershipReads.get()

        val dialogList = compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog()))
        val dialogHeight = dialogList.fetchSemanticsNode().boundsInRoot.height
        dialogList.performSemanticsAction(SemanticsActions.ScrollBy) { scrollBy -> scrollBy(0f, -dialogHeight) }
        compose.runOnIdle { api.showFirstCart = false }
        pullRefresh(dialogList)
        val submit = compose.onNodeWithTag("hibi-shopping-submit").performScrollTo().assertIsNotEnabled()
        destination.performScrollTo().assertTextEquals("Choose a cart")
        show("Coffee")
        draft.forEach { (field, value) ->
            compose.onNodeWithTag("hibi-shopping-item-$field").assert(hasText(value))
        }
        compose.runOnIdle {
            assertEquals(0, api.itemAdds)
            assertEquals(shoppingReads + 1, api.shoppingReads.get())
            assertEquals(membershipReads, api.membershipReads.get())
        }

        destination.performClick()
        compose.onNodeWithTag("hibi-shopping-choose-$CART_A").assertDoesNotExist()
        compose.onNodeWithTag("hibi-shopping-choose-$CART_B").performScrollTo().performClick()
        submit.performScrollTo().performClick()
        compose.onNodeWithTag("hibi-dialog-dismiss").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, api.itemAdds)
            assertEquals(CART_B, api.addedTo)
            assertEquals("Coffee", api.addedName)
        }
    }

    @Test fun catalogSuggestionsShowTwoRowsOfThreeAndScrollIndependently() {
        api.memberships[A] = "Garden"
        api.shoppingFixture = true
        val dark = mutableStateOf(false)
        val theme = HibiThemePreference(compose.activity, "test-shopping-appearance-${System.nanoTime()}")
        showScreen(fontScale = 1f, themePreference = theme, systemDark = { dark.value }, shoppingLocale = mutableStateOf("en"))
        assertPicker("Garden")
        compose.onNodeWithTag("hibi-shopping-cart-$CART_B").performScrollTo().performClick()
        compose.onNodeWithTag("hibi-shopping-actions-toggle").performClick()
        compose.onNodeWithTag("hibi-shopping-add-item").performClick()
        enter("hibi-shopping-item-name", "B")
        compose.onNodeWithTag("hibi-dialog-refresh").assertDoesNotExist()

        fun labelLayout(text: String): TextLayoutResult {
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(text, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
            return layouts.single().also { assertEquals(1, it.lineCount) }
        }
        fun lineWidth(layout: TextLayoutResult) = layout.getLineRight(0) - layout.getLineLeft(0)
        // Semantics returns the original font size, so compare the rendered glyph widths instead.
        fun naturalWidth(layout: TextLayoutResult) = with(layout.layoutInput) {
            val measurer = TextMeasurer(fontFamilyResolver, density, layoutDirection)
            lineWidth(measurer.measure(text, style, maxLines = 1, softWrap = false))
        }
        val shortLabel = labelLayout("Basil")
        val longLabel = labelLayout("Blackberries")
        assertEquals(naturalWidth(shortLabel), lineWidth(shortLabel), 1f)
        assertTrue(lineWidth(longLabel) < naturalWidth(longLabel))
        assertTrue(!longLabel.isLineEllipsized(0))

        val grid = compose.onNodeWithTag("hibi-shopping-suggestions").assertIsDisplayed()
        val field = compose.onNodeWithTag("hibi-shopping-item-name").assertIsDisplayed()
        val fieldBounds = field.fetchSemanticsNode().boundsInRoot
        val gridBounds = grid.fetchSemanticsNode().boundsInRoot
        val manual = compose.onNodeWithTag("hibi-shopping-use-manual").assertTextEquals("Use “B”")
        fun product(id: String) = compose.onNodeWithTag("hibi-shopping-suggestion-$id")
        val tiles = (listOf(manual) + listOf("bananas", "basil", "beetroot", "berries", "blackberries").map(::product))
            .map { it.assertIsDisplayed().fetchSemanticsNode().boundsInRoot }
        val minTouch = with(compose.density) { 48.dp.toPx() }
        assertEquals(gridBounds.top, tiles.first().top, 1f)
        assertEquals(gridBounds.bottom, tiles.last().bottom, 1f)
        assertTrue(tiles[3].top > tiles[0].bottom)
        tiles.chunked(3).forEach { row ->
            assertTrue(row.all { it.top == row.first().top })
            assertTrue(row.zipWithNext().all { (a, b) -> a.right < b.left })
        }
        tiles.forEach { tile ->
            assertEquals(tiles.first().width, tile.width, 1f)
            assertEquals(tiles.first().height, tile.height, 1f)
            assertTrue(tile.width >= minTouch && tile.height >= minTouch)
        }

        fun icon(tag: String) = compose.onNodeWithTag("$tag-icon", useUnmergedTree = true).assertIsDisplayed()
        val manualIcon = icon("hibi-shopping-use-manual")
        val bananaIcon = icon("hibi-shopping-suggestion-bananas")
        val iconSize = with(compose.density) { 52.dp.toPx() }
        val inset = with(compose.density) { 8.dp.toPx() }
        listOf(manualIcon, bananaIcon).zip(tiles).forEach { (node, tile) ->
            val bounds = node.fetchSemanticsNode().boundsInRoot
            assertEquals(iconSize, bounds.width, 1f)
            assertEquals(iconSize, bounds.height, 1f)
            assertEquals(tile.center.x, bounds.center.x, 1f)
            assertEquals(tile.top + inset, bounds.top, 1f)
        }
        val bananaLabel = compose.onNodeWithText("Bananas", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals(tiles[1].center.x, bananaLabel.center.x, 1f)
        assertTrue(bananaLabel.top > bananaIcon.fetchSemanticsNode().boundsInRoot.bottom)
        for (darkMode in listOf(false, true)) {
            compose.runOnIdle { dark.value = darkMode }
            val colors = TerraTheme.colors(darkMode)
            val tilePixels = product("bananas").captureToImage().toPixelMap()
            val iconPixels = bananaIcon.captureToImage().toPixelMap()
            assertEquals(colors.tint, tilePixels[3, tilePixels.height / 2])
            assertEquals(colors.tint, iconPixels[iconPixels.width / 2, 3])
            assertTrue((0 until iconPixels.height).any { y ->
                (0 until iconPixels.width).any { x -> iconPixels[x, y] == colors.muted }
            })
        }

        val blueberries = product("blueberries").assertIsNotDisplayed()
        grid.performTouchInput {
            swipe(start = Offset(width * 0.5f, height * 0.9f), end = Offset(width * 0.5f, height * 0.1f))
        }
        manual.assertIsNotDisplayed()
        assertEquals(fieldBounds, field.fetchSemanticsNode().boundsInRoot)
        grid.performScrollToKey("product-blueberries")
        blueberries.assertIsDisplayed().performClick()
        show("Blueberries")
        closeDialog()

        val typedName = "Custom ingredient for this recipe"
        enter("hibi-shopping-item-name", typedName)
        val manualLabel = "Use “$typedName”"
        assertTrue(labelLayout(manualLabel).isLineEllipsized(0))
        manual.assertTextEquals(manualLabel).assertIsDisplayed().performClick()
        show(typedName)
        compose.onNodeWithTag("hibi-shopping-submit").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(typedName, api.addedName) }
    }

    @Test fun catalogDialogKeepsDraftAcrossStepsAndUsesTwoRowsOfThreeAtLargeFontScale() {
        api.memberships[A] = "Garden"
        api.shoppingFixture = true
        val locale = mutableStateOf("en")
        showScreen(fontScale = 1.8f, shoppingLocale = locale)
        assertPicker("Garden")
        compose.onNodeWithTag("hibi-shopping-cart-$CART_B").performScrollTo().performClick()
        fun open() {
            compose.onNodeWithTag("hibi-shopping-actions-toggle").performClick()
            compose.onNodeWithTag("hibi-shopping-add-item").performClick()
        }
        fun preset(index: Int) = compose.onNodeWithTag("hibi-shopping-preset-$index")
        fun apricot() = compose.onNodeWithTag("hibi-shopping-suggestion-apricot").performScrollTo().performClick()

        open()
        show("Add item")
        compose.onNodeWithText("1 of 2").assertDoesNotExist()
        enter("hibi-shopping-item-name", "Apricots")
        apricot()
        show("Quantity")
        compose.onNodeWithText("2 of 2").assertDoesNotExist()
        preset(0).performScrollTo().assertTextEquals("6 pieces")
        closeDialog() // Back from the quantity step.
        compose.onNodeWithTag("hibi-shopping-item-name").assert(hasText("Apricots"))
        closeDialog()
        compose.runOnIdle { locale.value = "it" }

        open()
        compose.onNodeWithText("1 di 2").assertDoesNotExist()
        enter("hibi-shopping-item-name", "Albicocche")
        apricot()
        compose.onNodeWithText("2 di 2").assertDoesNotExist()
        val minTouch = with(compose.density) { 48.dp.toPx() }
        var previousTop = Float.NEGATIVE_INFINITY
        for (row in 0..1) {
            preset(row * 3).performScrollTo()
            val bounds = (0..2).map { preset(row * 3 + it).assertIsDisplayed().fetchSemanticsNode().boundsInRoot }
            assertTrue(bounds.all { it.width >= minTouch - 1 && it.height >= minTouch - 1 && it.top == bounds.first().top })
            assertTrue(bounds.first().top > previousTop && bounds.zipWithNext().all { (a, b) -> a.right < b.left })
            previousTop = bounds.first().top
        }
        preset(0).performScrollTo().assertTextEquals("6 pezzi").performClick().assertIsSelected()
        enter("hibi-shopping-item-quantity", "10 pezzi")
        preset(0).performScrollTo().assertIsNotSelected()
        enter("hibi-shopping-item-note", "Mature")
        closeDialog()
        compose.onNodeWithTag("hibi-shopping-item-name").assert(hasText("Albicocche"))
        apricot()
        compose.onNodeWithTag("hibi-shopping-item-quantity").performScrollTo().assert(hasText("10 pezzi"))
        compose.onNodeWithTag("hibi-shopping-item-note").performScrollTo().assert(hasText("Mature"))
        compose.onNodeWithTag("hibi-shopping-submit").performScrollTo().assertTextEquals("Aggiungi al carrello").performClick()
        compose.runOnIdle { assertEquals("Albicocca", api.addedName) }
    }

    @Test fun sharedCartLocalizesOnlyResolvedSelectionsAndKeepsSavedText() {
        api.memberships[A] = "Garden"
        api.shoppingFixture = true
        fun item(id: String, name: String, productId: String? = null, note: String? = null) =
            JSONObject().put("id", id).put("name", name).put("quantity", "500 g").put("note", note ?: JSONObject.NULL)
                .apply { productId?.let { put("catalogProductId", it) } }
        api.extraItems = listOf(
            item("wholegrain", "Pane integrale", "wholegrain-bread", "Ben cotto"),
            item("loaf", "Pane", "bread"),
            item("manual", "Pagnotta"),
            item("unresolved", "Scritto a mano", "missing-product"),
            item("iconless", "Sale", "salt"),
        )
        val locale = mutableStateOf("en")
        showScreen(fontScale = 1.8f, shoppingLocale = locale,
            shoppingSeed = HibiShoppingTest.ShoppingPublicationFixture().bundleWithIconlessProduct())
        assertPicker("Garden")
        compose.onNodeWithTag("hibi-shopping-cart-$CART_B").performScrollTo().performClick()
        waitForNode(hasText("Wholegrain bread")).assertIsDisplayed()
        fun row(id: String) = compose.onNodeWithTag("hibi-shopping-item-$id").performScrollTo()
        fun icon(id: String) = compose.onNodeWithTag("hibi-shopping-item-icon-$id", useUnmergedTree = true)
        fun child(id: String, text: String) = compose.onNode(hasText(text) and
            hasAnyAncestor(hasTestTag("hibi-shopping-item-$id")), useUnmergedTree = true)
        fun marker(id: String) = compose.onNodeWithTag("hibi-shopping-item-marker-$id", useUnmergedTree = true)
            .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnClick))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentDescription))
            .fetchSemanticsNode().boundsInRoot
        row("wholegrain").assertTextEquals("Wholegrain bread", "Original: Pane integrale", "Ben cotto", "500 g")
        icon("wholegrain").assertIsDisplayed()
        val iconSlot = marker("wholegrain")
        assertEquals(with(compose.density) { 28.dp.roundToPx() }.toFloat(), iconSlot.width, 1f)
        val name = child("wholegrain", "Wholegrain bread").fetchSemanticsNode().boundsInRoot
        for (text in listOf("Original: Pane integrale", "Ben cotto")) {
            val supporting = child("wholegrain", text).fetchSemanticsNode().boundsInRoot
            assertEquals(name.left, supporting.left, 1f)
            assertTrue(supporting.top >= name.bottom)
        }
        val right = child("wholegrain", "500 g").fetchSemanticsNode().boundsInRoot.right
        row("loaf").assertTextEquals("Bread", "Original: Pane", "500 g")
        icon("loaf").assertIsDisplayed()
        row("manual").assertTextEquals("Pagnotta", "500 g")
        val bulletSlot = marker("manual")
        assertEquals(iconSlot.left, bulletSlot.left, 1f)
        assertEquals(iconSlot.width, bulletSlot.width, 1f)
        assertEquals(name.left, child("manual", "Pagnotta").fetchSemanticsNode().boundsInRoot.left, 1f)
        assertEquals(right, child("manual", "500 g").fetchSemanticsNode().boundsInRoot.right, 1f)
        row("unresolved").assertTextEquals("Scritto a mano", "500 g")
        row("iconless").assertTextEquals("Salt", "Original: Sale", "500 g")
        listOf("manual", "unresolved", "iconless").forEach { icon(it).assertDoesNotExist() }
        compose.runOnIdle { locale.value = "it" }
        row("wholegrain").assertTextEquals("Pane integrale", "Ben cotto", "500 g")
        icon("wholegrain").assertIsDisplayed()
    }

    @Test fun cancellingAddItemDiscardsItsLateRefreshWithoutChangingShopping() {
        api.memberships[A] = "Garden"
        api.shoppingFixture = true
        showScreen(asyncTransport = true)
        assertPicker("Garden")
        waitForNode(hasTestTag("hibi-shopping-cart-$CART_A")).performClick()
        compose.onNodeWithTag("hibi-shopping-actions-toggle").performClick()
        compose.onNodeWithTag("hibi-shopping-add-item").performClick()
        enter("hibi-shopping-item-name", "Unsubmitted draft")
        val shoppingReads = api.shoppingReads.get()

        api.firstItemName = "Burrata"
        val held = api.holdNextShoppingRead()
        try {
            val heading = compose.onNode(hasText("Add item") and hasAnyAncestor(isDialog())).fetchSemanticsNode()
            val refresh = heading.config[SemanticsActions.CustomActions].single { it.label == "Refresh" }
            compose.runOnIdle { assertTrue(refresh.action()) }
            held.awaitStarted()
            compose.onNode(hasTestTag("hibi-refresh-indicator") and hasAnyAncestor(isDialog()))
                .performScrollTo().assertIsDisplayed()
            closeDialog()
            refreshIndicator().assertDoesNotExist()
            compose.onNodeWithText("Mozzarella").assertIsDisplayed()
        } finally {
            held.release()
        }
        held.awaitReleased()
        waitForNode(shoppingRefreshAvailable)
        compose.onNodeWithText("Mozzarella").assertIsDisplayed()
        compose.onNodeWithText("Burrata").assertDoesNotExist()
        refreshIndicator().assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(shoppingReads + 1, api.shoppingReads.get())
            assertEquals(0, api.itemAdds)
        }
    }

    @Test fun pendingInvitationsPullAndTapRefreshOnlyTheDialogData() {
        api.memberships[A] = "Garden"
        api.shoppingFixture = true
        showScreen()
        assertPicker("Garden")
        openSpaces("invitations")
        show("No pending invitations.")
        val membershipReads = api.membershipReads.get()
        val shoppingReads = api.shoppingReads.get()
        val invitationReads = api.invitationReads.get()

        compose.runOnIdle { api.pendingInvite = true }
        pullRefresh(compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog())))
        val revoke = compose.onNodeWithTag("hibi-revoke-$INVITE").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("No pending invitations.").assertDoesNotExist()
        assertEquals(invitationReads + 1, api.invitationReads.get())

        compose.runOnIdle { api.pendingInvite = false }
        tapDialogRefresh()
        show("No pending invitations.")
        revoke.assertDoesNotExist()
        compose.onNodeWithText("Refresh invitations").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(invitationReads + 2, api.invitationReads.get())
            assertEquals(membershipReads, api.membershipReads.get())
            assertEquals(shoppingReads, api.shoppingReads.get())
            assertEquals(0, api.issues)
            assertEquals(0, api.revocations)
        }
    }

    @Test fun shoppingGroupsProductTextWithoutAStandingRefreshOrContextHint() {
        api.memberships[A] = "Garden"
        api.shoppingFixture = true
        val longName = "Fresh whole milk mozzarella from the neighbourhood market for Friday dinner and Saturday lunch"
        val quantity = "2 packs"
        api.firstItemName = longName
        api.firstItemQuantity = quantity
        showScreen(fontScale = 1.6f)
        assertPicker("Garden")
        compose.onNodeWithText("Refresh carts").assertDoesNotExist()
        compose.onNodeWithText("Touch and hold a cart or item for more options.").assertDoesNotExist()
        compose.onNodeWithText("Carts").assertIsDisplayed()
        compose.onNodeWithText("2", useUnmergedTree = true).assertDoesNotExist()
        val firstCart = compose.onNodeWithTag("hibi-shopping-cart-$CART_A").assertIsDisplayed()
        val secondCart = compose.onNodeWithTag("hibi-shopping-cart-$CART_B").assertIsDisplayed()
        firstCart.performClick()
        val expectedInset = with(compose.density) { 6.dp.toPx() }
        listOf(CART_A to firstCart, CART_B to secondCart).forEach { (id, header) ->
            val icon = compose.onNodeWithTag("hibi-shopping-cart-icon-$id", useUnmergedTree = true).assertIsDisplayed()
            val inset = icon.fetchSemanticsNode().boundsInRoot.left - header.fetchSemanticsNode().boundsInRoot.left
            assertEquals(expectedInset, inset, 1f)
        }
        val rule = compose.onNodeWithTag("hibi-shopping-cart-rule-$CART_A").assertIsDisplayed()
        val title = compose.onNodeWithText("Esselunga", useUnmergedTree = true)
        assertEquals(title.fetchSemanticsNode().boundsInRoot.left, rule.fetchSemanticsNode().boundsInRoot.left, 1f)
        compose.onNodeWithTag("hibi-shopping-cart-rule-$CART_B").assertDoesNotExist()
        val row = compose.onNodeWithTag("hibi-shopping-item-$ITEM_A").assertTextEquals(longName, quantity)
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentDescription))
        val rowBounds = row.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val name = compose.onNodeWithText(longName, useUnmergedTree = true).assertIsDisplayed()
        val nameBounds = name.fetchSemanticsNode().boundsInRoot
        val quantityBounds = compose.onNodeWithText(quantity, useUnmergedTree = true).assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        val minTouch = with(compose.density) { 48.dp.roundToPx() }.toFloat()
        assertTrue(rowBounds.height >= minTouch)
        assertTrue(nameBounds.left > firstCart.fetchSemanticsNode().boundsInRoot.left)
        assertTrue(nameBounds.right < quantityBounds.left)
        name.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { action ->
            val layout = mutableListOf<TextLayoutResult>()
            assertTrue(action(layout))
            assertTrue(layout.single().lineCount > 1)
            assertTrue(!layout.single().hasVisualOverflow)
        }
        secondCart.assertExists()

    }

    @Test fun onlyRightSwipeOpensCartRemovalAndConfirmationDeletesIt() {
        api.memberships[A] = "Garden"
        api.shoppingFixture = true
        showScreen()
        assertPicker("Garden")
        val cart = compose.onNodeWithTag("hibi-shopping-cart-$CART_A")
            .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnLongClick))
        assertEquals(listOf("Move cart down"), cart.fetchSemanticsNode().config[SemanticsActions.CustomActions].map { it.label })
        val confirm = compose.onNodeWithTag("hibi-shopping-confirm-delete")
        cart.performTouchInput { longClick(center) }
        confirm.assertDoesNotExist()
        cart.performTouchInput { swipe(start = centerRight - Offset(width * 0.2f, 0f), end = centerLeft + Offset(width * 0.2f, 0f)) }
        confirm.assertDoesNotExist()
        val shortDrag = with(compose.density) { 24.dp.toPx() }
        cart.performTouchInput { swipe(start = center, end = center + Offset(shortDrag, 0f)) }
        confirm.assertDoesNotExist()

        val cartIcon = compose.onNodeWithTag("hibi-shopping-cart-icon-$CART_A", useUnmergedTree = true)
        val trash = compose.onNodeWithTag("hibi-shopping-cart-swipe-trash", useUnmergedTree = true)
        val keepSwiping = compose.onNodeWithText("Keep swiping")
        val release = compose.onNodeWithText("Release to delete")
        val atRest = cartIcon.fetchSemanticsNode().boundsInRoot.left
        val previewDrag = with(compose.density) { 36.dp.toPx() }
        val armedDrag = with(compose.density) { 90.dp.toPx() }
        var origin = Offset.Zero
        cart.performTouchInput {
            origin = Offset(width * 0.2f, center.y)
            down(origin)
            moveTo(origin + Offset(previewDrag, 0f))
        }
        keepSwiping.assertIsDisplayed()
        assertTrue(cartIcon.fetchSemanticsNode().boundsInRoot.left > atRest)
        trash.assertDoesNotExist()
        cart.performTouchInput { moveTo(origin + Offset(armedDrag, 0f)) }
        release.assertIsDisplayed()
        trash.assertIsDisplayed()
        confirm.assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, api.cartDeletes) }

        cart.performTouchInput { moveTo(origin + Offset(previewDrag, 0f)) }
        release.assertDoesNotExist()
        cart.performTouchInput { up() }
        confirm.assertDoesNotExist()
        assertEquals(atRest, cartIcon.fetchSemanticsNode().boundsInRoot.left)

        cart.performTouchInput {
            down(origin)
            moveTo(origin + Offset(armedDrag, 0f))
        }
        release.assertIsDisplayed()
        cart.performTouchInput { up() }
        compose.onNodeWithText("Delete cart?").assertIsDisplayed()
        confirm.assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, api.cartDeletes) }
        closeDialog()
        cart.assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, api.cartDeletes) }
        swipeRightOnShoppingRow(cart)
        confirm.performClick()
        cart.assertDoesNotExist()
        compose.onNodeWithTag("hibi-shopping-cart-$CART_B").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, api.cartDeletes) }
    }

    @Test fun onlyACompletedRightSwipeDeletesAnItemWithoutConfirmation() {
        api.memberships[A] = "Garden"
        api.shoppingFixture = true
        showScreen()
        assertPicker("Garden")
        val cart = compose.onNodeWithTag("hibi-shopping-cart-$CART_A").performClick()
        val row = compose.onNodeWithTag("hibi-shopping-item-$ITEM_A")
            .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnClick))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnLongClick))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.CustomActions))
        val dialog = compose.onNode(isDialog())
        row.performTouchInput { click(center) }
        row.performTouchInput { longClick(center) }
        row.performTouchInput { swipe(Offset(width * 0.8f, center.y), Offset(width * 0.2f, center.y)) }
        val shortDrag = with(compose.density) { 24.dp.toPx() }
        row.performTouchInput { swipe(start = center, end = center + Offset(shortDrag, 0f)) }
        row.assertIsDisplayed()
        dialog.assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, api.itemDeletes) }

        row.performTouchInput {
            down(Offset(width * 0.2f, center.y))
            moveTo(Offset(width * 0.8f, center.y))
        }
        compose.onNodeWithText("Release to delete").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, api.itemDeletes) }
        row.performTouchInput { up() }
        row.assertDoesNotExist()
        dialog.assertDoesNotExist()
        cart.assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, api.itemDeletes) }
    }

    @Test fun itemSwipeShowsThePreviewAndDisarmsWhenReversedOrCancelled() {
        api.memberships[A] = "Garden"
        api.shoppingFixture = true
        val dark = mutableStateOf(false)
        val locale = mutableStateOf("en")
        showScreen(fontScale = 1.3f, systemDark = { dark.value }, shoppingLocale = locale)
        assertPicker("Garden")
        compose.onNodeWithTag("hibi-shopping-cart-$CART_A").performClick()
        val row = compose.onNodeWithTag("hibi-shopping-item-$ITEM_A")
        val marker = compose.onNodeWithTag("hibi-shopping-item-marker-$ITEM_A", useUnmergedTree = true)
        val trash = compose.onNodeWithTag("hibi-shopping-item-swipe-trash", useUnmergedTree = true)
        val shortDrag = with(compose.density) { 36.dp.toPx() }
        val longDrag = with(compose.density) { 90.dp.toPx() }

        for (darkMode in listOf(false, true)) {
            compose.runOnIdle {
                dark.value = darkMode
                locale.value = if (darkMode) "it" else "en"
            }
            val keepSwiping = compose.onNodeWithText(if (darkMode) "Continua a scorrere" else "Keep swiping")
            val release = compose.onNodeWithText(if (darkMode) "Rilascia per eliminare" else "Release to delete")
            val colors = TerraTheme.colors(darkMode)
            val startX = marker.fetchSemanticsNode().boundsInRoot.left
            var origin = Offset.Zero
            row.performTouchInput {
                origin = Offset(width * 0.2f, center.y)
                down(origin)
                moveTo(origin + Offset(shortDrag, 0f))
            }
            keepSwiping.assertIsDisplayed()
            release.assertDoesNotExist()
            trash.assertDoesNotExist()
            val shiftedX = marker.fetchSemanticsNode().boundsInRoot.left
            assertTrue(shiftedX > startX)
            val draggingPixels = row.captureToImage().toPixelMap()
            assertEquals(colors.tint, draggingPixels[4, draggingPixels.height / 2])

            row.performTouchInput { moveTo(origin + Offset(longDrag, 0f)) }
            release.assertIsDisplayed()
            keepSwiping.assertDoesNotExist()
            trash.assertIsDisplayed()
            assertTrue(marker.fetchSemanticsNode().boundsInRoot.left > shiftedX)
            val armedPixels = row.captureToImage().toPixelMap()
            assertEquals(colors.danger, armedPixels[4, armedPixels.height / 2])
            compose.runOnIdle { assertEquals(0, api.itemDeletes) }

            row.performTouchInput { moveTo(origin + Offset(shortDrag, 0f)) }
            keepSwiping.assertIsDisplayed()
            release.assertDoesNotExist()
            trash.assertDoesNotExist()
            row.performTouchInput { up() }
            keepSwiping.assertDoesNotExist()
            assertEquals(startX, marker.fetchSemanticsNode().boundsInRoot.left)

            row.performTouchInput {
                down(origin)
                moveTo(origin + Offset(longDrag, 0f))
            }
            release.assertIsDisplayed()
            row.performTouchInput { cancel() }
            release.assertDoesNotExist()
            trash.assertDoesNotExist()
            assertEquals(startX, marker.fetchSemanticsNode().boundsInRoot.left)
            row.assertIsDisplayed()
            compose.runOnIdle { assertEquals(0, api.itemDeletes) }
        }
    }

    @Test fun holdingAndDraggingChangesTheDefaultAfterSaving() {
        api.memberships[A] = "Garden"
        api.shoppingFixture = true
        showScreen()
        assertPicker("Garden")
        val first = compose.onNodeWithTag("hibi-shopping-cart-$CART_A").performClick()
        val second = compose.onNodeWithTag("hibi-shopping-cart-$CART_B")
        val distance = second.fetchSemanticsNode().boundsInRoot.center.y - first.fetchSemanticsNode().boundsInRoot.center.y
        val slack = with(compose.density) { 8.dp.toPx() }
        val reads = api.shoppingReads.get()
        first.performTouchInput {
            down(center)
            advanceEventTime(750)
            moveTo(center + Offset(0f, distance + slack))
        }
        compose.onNodeWithTag("hibi-shopping-drop-target").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, api.cartMoves) }
        first.performTouchInput { up() }
        compose.runOnIdle {
            assertEquals(listOf(CART_B, CART_A), api.cartOrder)
            assertEquals(1, api.cartMoves)
            assertEquals(reads + 1, api.shoppingReads.get())
        }
        assertTrue(second.fetchSemanticsNode().boundsInRoot.top < first.fetchSemanticsNode().boundsInRoot.top)
        compose.onNodeWithTag("hibi-shopping-item-$ITEM_A").assertIsDisplayed()
        compose.onNodeWithTag("hibi-shopping-confirm-delete").assertDoesNotExist()
        refreshShoppingViaAccessibility()
        assertTrue(second.fetchSemanticsNode().boundsInRoot.top < first.fetchSemanticsNode().boundsInRoot.top)
        compose.onNodeWithTag("hibi-shopping-actions-toggle").performClick()
        compose.onNodeWithTag("hibi-shopping-add-item").performClick()
        compose.onNodeWithTag("hibi-shopping-cart-destination").assertTextEquals("Cart: Amazon")
        closeDialog()

        val upward = second.fetchSemanticsNode().boundsInRoot.center.y - first.fetchSemanticsNode().boundsInRoot.center.y
        first.performTouchInput {
            down(center)
            advanceEventTime(750)
            moveTo(center + Offset(0f, upward - slack))
            up()
        }
        compose.runOnIdle {
            assertEquals(listOf(CART_A, CART_B), api.cartOrder)
            assertEquals(2, api.cartMoves)
        }
        assertTrue(first.fetchSemanticsNode().boundsInRoot.top < second.fetchSemanticsNode().boundsInRoot.top)
    }

    @Test fun aCancelledDragOrFailedMoveDoesNotChangeTheDefaultCart() {
        api.memberships[A] = "Garden"
        api.shoppingFixture = true
        showScreen()
        assertPicker("Garden")
        val first = compose.onNodeWithTag("hibi-shopping-cart-$CART_A")
        val second = compose.onNodeWithTag("hibi-shopping-cart-$CART_B")
        val distance = second.fetchSemanticsNode().boundsInRoot.center.y - first.fetchSemanticsNode().boundsInRoot.center.y
        first.performTouchInput {
            down(center)
            advanceEventTime(750)
            moveTo(center + Offset(0f, distance + 8f))
            cancel()
        }
        compose.onNodeWithTag("hibi-shopping-drop-target").assertDoesNotExist()
        val move = second.fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == "Move cart up" }
        compose.runOnIdle {
            assertEquals(0, api.cartMoves)
            api.failCartMove = true
            assertTrue(move.action())
        }
        compose.onNodeWithTag("hibi-shopping-refresh").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf(CART_A, CART_B), api.cartOrder) }
        assertTrue(first.fetchSemanticsNode().boundsInRoot.top < second.fetchSemanticsNode().boundsInRoot.top)
        compose.onNodeWithTag("hibi-shopping-actions-toggle").performClick()
        compose.onNodeWithTag("hibi-shopping-add-item").performClick()
        compose.onNodeWithTag("hibi-shopping-cart-destination").assertTextEquals("Cart: Esselunga")
    }

    private fun swipeRightOnShoppingRow(node: SemanticsNodeInteraction) = node.performTouchInput {
        swipe(start = Offset(width * 0.2f, center.y), end = Offset(width * 0.8f, center.y))
    }

    @Test fun emptyStateCreateOpensTheNewSpaceAfterSuccess() {
        showScreen()
        compose.onNodeWithTag("hibi-current-section").assertDoesNotExist()
        compose.onNodeWithTag("hibi-current-space").assertDoesNotExist()
        compose.onNodeWithTag("hibi-sections-toggle").assertDoesNotExist()
        compose.onNodeWithText("Create a space").performScrollTo().performClick()
        enter("hibi-space-name", "Garden")
        click("Create space")
        assertPicker("Garden")
        compose.onNodeWithTag("hibi-current-section").assertIsDisplayed()
    }

    @Test fun createShareRevokeAndLeaveLastMembership() {
        showScreen()
        assertPicker("Choose space")
        openSpaces("create")
        enter("hibi-space-name", "Garden")
        click("Create space")
        assertPicker("Garden")
        openSpaces("invite")
        compose.runOnIdle { assertEquals(0, api.issues) }
        click("Create invitation")
        show(ISSUED_CODE)
        click("Share code")
        compose.runOnIdle { assertEquals(ISSUED_CODE, shared) }
        closeDialog()
        compose.onNodeWithText(ISSUED_CODE).assertDoesNotExist()
        openSpaces("invitations")
        compose.onNodeWithTag("hibi-revoke-$INVITE").performScrollTo().performClick()
        show("No pending invitations.")
        closeDialog()
        openSpaces("leave")
        compose.runOnIdle { assertEquals(0, api.leaves) }
        click("Confirm leave")
        assertPicker("Choose space")
        compose.onNodeWithTag("hibi-dialog-dismiss").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, api.leaves)
            assertEquals(1, api.revocations)
        }
    }

    @Test fun explicitAcceptanceAndSameNameSelectionAcrossScreens() {
        api.memberships[A] = "Garden"
        showScreen()
        assertPicker("Garden") // The only membership is selected on the first successful load.
        openSpaces("join")
        enter("hibi-invite-code", "unavailable")
        compose.runOnIdle { assertEquals(0, api.accepts) }
        click("Confirm acceptance")
        show("This invitation is unavailable.")
        compose.onNodeWithTag("hibi-space-$B").assertDoesNotExist()

        enter("hibi-invite-code", "join-code")
        compose.runOnIdle { assertEquals(1, api.accepts) }
        click("Confirm acceptance")
        assertPicker("2 · Garden")
        picker().performClick()
        compose.onNodeWithTag("hibi-space-$A").assert(hasContentDescription("1 · Garden"))
        compose.onNodeWithTag("hibi-space-$B").assert(hasContentDescription("2 · Garden")).assertIsSelected()
        select(A)
        assertPicker("1 · Garden")
        picker().performClick()
        compose.onNodeWithTag("hibi-space-$A").assertIsSelected()
        select(B)
        assertPicker("2 · Garden")

        compose.runOnIdle { api.memberships.remove(B) }
        picker().performClick()
        compose.onNodeWithTag("hibi-space-refresh").assertTextEquals("Refresh spaces").assertIsDisplayed().performClick()
        assertPicker("Choose space")
        picker().performClick()
        compose.onNodeWithTag("hibi-space-$A").assert(hasContentDescription("Garden"))
        compose.onNodeWithTag("hibi-space-$B").assertDoesNotExist()
    }

    @Test fun switchingSpacesKeepsNotesAndRestoresTheDestination() {
        api.memberships[A] = "Garden"
        api.memberships[B] = "Kitchen"
        navigation.write(ACCOUNT_1, HibiDestination(HibiSection.SHOPPING, A))
        val savedState = showScreen()
        assertPicker("Garden")

        val title = compose.onNodeWithTag("hibi-current-section")
        title.assert(hasText("Shopping") or hasText("Spesa")).assertIsDisplayed()
        compose.onNodeWithTag("hibi-sections-toggle").performClick()
        compose.onNodeWithTag("hibi-section-notes").performClick()
        val notes = hasText("Notes") or hasText("Note")
        title.assert(notes).assertIsDisplayed()

        picker().performClick()
        compose.onNodeWithTag("hibi-space-$B").performClick()
        assertPicker("Kitchen")
        title.assert(notes).assertIsDisplayed()
        compose.runOnIdle { assertEquals(HibiDestination(HibiSection.NOTES, B), navigation.read(ACCOUNT_1)) }
        savedState.emulateSavedInstanceStateRestore()
        assertPicker("Kitchen")
        title.assert(notes).assertIsDisplayed()

        compose.onNodeWithContentDescription("Account").performClick()
        compose.onNodeWithTag("hibi-sign-out").performClick()
        signIn()
        assertPicker("Choose space")
        compose.runOnIdle { assertEquals(HibiDestination(HibiSection.SHOPPING, null), navigation.read(ACCOUNT_2)) }
    }

    @Test fun captureCompactNavigationWithAnActiveSpace() {
        api.memberships[A] = "Coppia"
        navigation.write(ACCOUNT_1, HibiDestination(HibiSection.NOTES, A))
        showScreen()
        assertPicker("Coppia")
        val account = compose.onNodeWithContentDescription("Account").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val title = compose.onNodeWithTag("hibi-current-section").assert(hasText("Notes"))
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val picker = compose.onNodeWithContentDescription("Spaces").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val spaceName = compose.onNodeWithTag("hibi-current-space").fetchSemanticsNode().boundsInRoot
        val window = compose.onRoot().fetchSemanticsNode().boundsInRoot
        val minTouch = with(compose.density) { 48.dp.roundToPx() }.toFloat()
        assertEquals(window.center.x, spaceName.center.x, 1f)
        assertEquals(window.center.x, title.center.x, 1f)
        assertTrue(spaceName.bottom <= title.top && spaceName.height < title.height)
        assertTrue(picker.right < title.left && title.right < account.left)
        assertEquals(picker.left - window.left, window.right - account.right, 1f)
        compose.onNode(hasTestTag("hibi-space-picker") and hasText("Coppia")).assertDoesNotExist()
        assertTrue(picker.height >= minTouch && account.height >= minTouch && account.width >= minTouch)
        val toggle = compose.onNodeWithTag("hibi-sections-toggle").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals(title.center.x, toggle.center.x, 1f)
        assertTrue(toggle.width >= minTouch)
        assertTrue(toggle.top > title.bottom && toggle.height >= minTouch)
        val screen = compose.activity.windowManager.maximumWindowMetrics.bounds
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        compose.onNodeWithTag("hibi-sections-toggle").performClick()
        compose.onNodeWithTag("hibi-section-notes").assertIsSelected().assertIsDisplayed()
        // Wait for the window compositor as well as Compose's semantics tree before each capture.
        device.waitForIdle(2_000)
        captureVerificationImage("compact-navigation-open", screen)
        device.pressBack()
        compose.onNodeWithTag("hibi-section-notes").assertDoesNotExist()
        compose.onNodeWithTag("hibi-sections-toggle").assert(hasText("Sections")).assertIsDisplayed()
        device.waitForIdle(2_000)
        captureVerificationImage("compact-navigation-closed", screen)
        picker().performClick()
        compose.onNodeWithTag("hibi-space-create").assertIsDisplayed()
        device.waitForIdle(2_000)
        captureVerificationImage("compact-navigation-spaces", screen)
        device.pressBack()
        compose.onNodeWithContentDescription("Account").performClick()
        compose.onNodeWithTag("hibi-sign-out").assertIsDisplayed()
        device.waitForIdle(2_000)
        captureVerificationImage("compact-navigation-account", screen)
    }

    @Test fun allFourWheelHandlesKeepTheirCaptionsAndPositionWhenOpened() {
        api.memberships[A] = "Garden"
        api.memberships[B] = "Kitchen"
        api.shoppingFixture = true
        navigation.write(ACCOUNT_1, HibiDestination(HibiSection.SHOPPING, A))
        showScreen()
        assertPicker("Garden")
        val handles = listOf(
            Triple("hibi-space-picker", "Spaces", 0f),
            Triple("hibi-account", "Account", 1f),
            Triple("hibi-shopping-actions-toggle", "Actions", 1f),
            Triple("hibi-sections-toggle", "Sections", 0.5f),
        )
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val screen = compose.activity.windowManager.maximumWindowMetrics.bounds
        val leftInset = compose.runOnIdle {
            requireNotNull(ViewCompat.getRootWindowInsets(compose.activity.window.decorView)).getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            ).left
        }
        val rootLeft = compose.onRoot().fetchSemanticsNode().boundsInRoot.left
        val listLeft = compose.onNodeWithTag("hibi-shopping-list").assertIsDisplayed().fetchSemanticsNode().boundsInRoot.left
        val gutter = with(compose.density) { 12.dp.roundToPx() }.toFloat()
        assertEquals(rootLeft + leftInset + gutter, listLeft, 1f)
        device.waitForIdle(2_000)
        captureVerificationImage("labelled-wheel-handles-closed", screen)
        for ((tag, label, anchorFraction) in handles) {
            val handle = compose.onNodeWithTag(tag).assertTextEquals(label).assertIsDisplayed()
            fun anchor(): Offset {
                val coordinates = handle.fetchSemanticsNode().layoutInfo.coordinates
                return coordinates.positionOnScreen() + Offset(coordinates.size.width * anchorFraction, 0f)
            }
            val closedAnchor = anchor()
            handle.performClick()
            handle.assertTextEquals("Close").assert(hasContentDescription("Close $label")).assertIsDisplayed()
            val openAnchor = anchor()
            assertEquals(closedAnchor.x, openAnchor.x, 1f)
            assertEquals(closedAnchor.y, openAnchor.y, 1f)
            val (firstTag, secondTag) = when (label) {
                "Spaces" -> "hibi-space-$A" to "hibi-space-$B"
                "Account" -> "hibi-open-theme" to "hibi-open-language"
                "Actions" -> "hibi-shopping-new-cart" to "hibi-shopping-add-item"
                else -> "hibi-section-shopping" to "hibi-section-tasks"
            }
            fun itemCenter(tag: String) = compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot.center
            val first = itemCenter(firstTag)
            val second = itemCenter(secondTag)
            if (label == "Spaces") assertTrue(first.x > second.x)
            else assertTrue(first.x < second.x)
            if (label == "Spaces" || label == "Account") assertTrue(first.y < second.y)
            else assertTrue(first.y > second.y)
            if (label != "Sections") {
                val handleBounds = handle.fetchSemanticsNode().boundsInRoot
                val halfSlot = with(compose.density) { 24.dp.toPx() }
                val radius = with(compose.density) { 152.dp.toPx() }
                val pivot = Offset(
                    if (label == "Spaces") handleBounds.left + halfSlot else handleBounds.right - halfSlot,
                    handleBounds.top + halfSlot,
                )
                assertEquals("$label keeps the corner pivot", radius, (first - pivot).getDistance(), 2f)
                val slots = if (label == "Account") 3 else 2
                val equalSlotGap = 2 * radius * sin(Math.toRadians(45.0 / slots)).toFloat()
                assertEquals("$label evenly divides the quarter arc", equalSlotGap, (first - second).getDistance(), 2f)
            }
            if (label == "Sections") {
                val selected = compose.onNodeWithTag("hibi-section-shopping").assertIsSelected()
                val pixels = selected.captureToImage().toPixelMap()
                val fill = pixels[pixels.width / 2, pixels.height / 5]
                // The accent fill remains visible where the decorative check used to sit.
                for (x in 36..39) for (y in 37..40) {
                    assertEquals(fill, pixels[pixels.width * x / 48, pixels.height * y / 48])
                }
                device.waitForIdle(2_000)
                captureVerificationImage("labelled-wheel-handles-open", screen)
            }
            handle.performClick().assertTextEquals(label).assertIsDisplayed()
        }
    }

    @Test fun shoppingActionsOpenFromTheBottomRightHandle() {
        api.memberships[A] = "Garden"
        api.shoppingFixture = true
        navigation.write(ACCOUNT_1, HibiDestination(HibiSection.SHOPPING, A))
        showScreen()
        assertPicker("Garden")

        val actions = compose.onNodeWithTag("hibi-shopping-actions-toggle").assertIsDisplayed()
        val bounds = actions.fetchSemanticsNode().boundsInRoot
        val sections = compose.onNodeWithTag("hibi-sections-toggle").fetchSemanticsNode().boundsInRoot
        val account = compose.onNodeWithTag("hibi-account").fetchSemanticsNode().boundsInRoot
        assertEquals(account.right, bounds.right, 1f)
        assertEquals(sections.bottom, bounds.bottom, 1f)
        assertTrue(sections.right < bounds.left)

        actions.performTouchInput { swipe(start = center, end = Offset(-width * 0.3f, -height * 0.65f)) }
        val anchor = actions.assertTextEquals("Close").fetchSemanticsNode().boundsInRoot
        val newCart = compose.onNodeWithTag("hibi-shopping-new-cart").assertIsDisplayed()
        val addItem = compose.onNodeWithTag("hibi-shopping-add-item").assertIsDisplayed()
        compose.onNode(hasText("Refresh") or hasContentDescription("Refresh")).assertDoesNotExist()
        val first = newCart.fetchSemanticsNode().boundsInRoot
        val second = addItem.fetchSemanticsNode().boundsInRoot
        assertTrue(first.center.x < second.center.x && second.center.x < anchor.center.x)
        assertTrue(second.center.y < first.center.y && first.center.y < anchor.center.y)
        newCart.performTouchInput { click(center) }
        compose.onNodeWithTag("hibi-shopping-submit").assertTextEquals("Create cart").assertIsDisplayed()
    }

    @Test fun shoppingActionsKeepTheirListAtLargeFontScale() {
        api.memberships[A] = "Garden"
        api.shoppingFixture = true
        navigation.write(ACCOUNT_1, HibiDestination(HibiSection.SHOPPING, A))
        showScreen(fontScale = 1.6f)
        assertPicker("Garden")

        val actions = compose.onNodeWithTag("hibi-shopping-actions-toggle").assertIsDisplayed()
        actions.performClick().assertTextEquals("Close")
        compose.onNodeWithTag("hibi-wheel-arc").assertDoesNotExist()
        compose.onNodeWithTag("hibi-shopping-new-cart").assertIsDisplayed()
        compose.onNodeWithTag("hibi-shopping-add-item").assertIsDisplayed()
        compose.onNode(hasText("Refresh") or hasContentDescription("Refresh")).assertDoesNotExist()
        UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).pressBack()
        actions.assertTextEquals("Actions").assertIsDisplayed()
    }

    @Test fun shoppingRetryAndSpaceCommandsStayAlignedAndUsable() {
        api.memberships[A] = "Garden"
        api.failShoppingLoad = true
        navigation.write(ACCOUNT_1, HibiDestination(HibiSection.SHOPPING, A))
        showScreen()
        assertPicker("Garden")
        val retry = compose.onNodeWithTag("hibi-shopping-refresh").assertTextEquals("Retry").assertIsDisplayed()
        val message = compose.onNodeWithText("Could not load shopping carts. Try again.").assertIsDisplayed()
        refreshIndicator().assertDoesNotExist()
        val retryBounds = retry.fetchSemanticsNode().boundsInRoot
        val minTouch = with(compose.density) { 48.dp.roundToPx() }.toFloat()
        assertEquals(message.fetchSemanticsNode().boundsInRoot.left, retryBounds.left, 1f)
        assertTrue(retryBounds.width >= minTouch && retryBounds.height >= minTouch)

        picker().performClick()
        fun commandBounds(action: String) = compose.onNodeWithTag("hibi-space-$action")
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val create = commandBounds("create")
        val join = commandBounds("join")
        val refresh = commandBounds("refresh")
        val leave = commandBounds("leave")
        assertEquals(create.left, refresh.left, 1f)
        assertEquals(join.left, leave.left, 1f)
        assertEquals(create.center.y, join.center.y, 1f)
        assertEquals(refresh.center.y, leave.center.y, 1f)
        assertTrue(listOf(create, join, refresh, leave).all { it.width >= minTouch && it.height >= minTouch })
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        device.waitForIdle(2_000)
        captureVerificationImage("shopping-retry-space-commands", compose.activity.windowManager.maximumWindowMetrics.bounds)
        device.pressBack()
        compose.runOnIdle { api.failShoppingLoad = false }
        retry.performClick()
        retry.assertDoesNotExist()
        message.assertDoesNotExist()
    }

    @Test fun largeTextSpaceSelectorOpensTheSameDialogAndBackKeepsTheSection() {
        api.memberships[A] = "Garden"
        navigation.write(ACCOUNT_1, HibiDestination(HibiSection.NOTES, A))
        showScreen(fontScale = 1.6f)
        assertPicker("Garden")
        picker().performClick()
        compose.onNodeWithTag("hibi-wheel-arc").assertDoesNotExist()
        compose.onNodeWithTag("hibi-space-join").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Invitation code").performScrollTo().assertIsDisplayed()
        val dismiss = compose.onNodeWithTag("hibi-dialog-dismiss").performScrollTo().assertIsDisplayed()
        val minTouch = with(compose.density) { 48.dp.roundToPx() }.toFloat()
        val dismissBounds = dismiss.fetchSemanticsNode().boundsInRoot
        assertTrue(dismissBounds.width >= minTouch && dismissBounds.height >= minTouch)
        UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).pressBack()
        compose.onNodeWithTag("hibi-dialog-dismiss").assertDoesNotExist()
        assertPicker("Garden")
        compose.onNodeWithTag("hibi-current-section").assertTextEquals("Notes")
    }

    @Test fun longSpaceNameStaysBetweenTheCornerControls() {
        val longName = "The shared space for our garden plans and projects this summer"
        api.memberships[A] = longName
        showScreen()
        assertPicker(longName)
        val space = compose.onNodeWithTag("hibi-current-space").fetchSemanticsNode().boundsInRoot
        val picker = picker().fetchSemanticsNode().boundsInRoot
        val account = compose.onNodeWithContentDescription("Account").fetchSemanticsNode().boundsInRoot
        assertTrue(space.left > picker.right && space.right < account.left)
        compose.onNodeWithTag("hibi-current-section").assertTextEquals("Shopping").assertIsDisplayed()
    }

    @Test fun upwardsSwipeFromSectionsOpensAnUnfilledSemicircle() {
        api.memberships[A] = "Garden"
        showScreen()
        assertPicker("Garden")
        val sections = compose.onNodeWithTag("hibi-sections-toggle").assertIsDisplayed()
        val heading = compose.onNodeWithTag("hibi-current-section").fetchSemanticsNode().boundsInRoot
        assertEquals(heading.center.x, sections.fetchSemanticsNode().boundsInRoot.center.x, 1f)
        sections.performTouchInput { swipe(start = center, end = Offset(center.x, -height.toFloat())) }

        val anchor = sections.assertTextEquals("Close").fetchSemanticsNode().boundsInRoot
        val first = compose.onNodeWithTag("hibi-section-shopping").assertIsDisplayed().fetchSemanticsNode().boundsInRoot.center
        val alarms = compose.onNodeWithTag("hibi-section-alarms").assertIsDisplayed()
        val last = alarms.fetchSemanticsNode().boundsInRoot.center
        val pivot = Offset(anchor.center.x, anchor.top + with(compose.density) { 24.dp.toPx() })
        assertTrue(first.x < pivot.x && last.x > pivot.x)
        assertEquals(pivot.x, (first.x + last.x) / 2f, 2f)
        assertEquals(first.y, last.y, 2f)
        val tasks = compose.onNodeWithTag("hibi-section-tasks").fetchSemanticsNode().boundsInRoot.center
        assertEquals("Sections rotates around its handle", (first - pivot).getDistance(), (tasks - pivot).getDistance(), 2f)
        val wheel = compose.onNodeWithTag("hibi-wheel-arc")
        val wheelTop = wheel.fetchSemanticsNode().boundsInRoot.top
        val pixels = wheel.captureToImage().toPixelMap()
        val sampleY = (pivot.y - with(compose.density) { 60.dp.toPx() } - wheelTop).toInt()
        assertEquals("The wheel interior should not be filled", pixels[4, sampleY], pixels[pixels.width / 2, sampleY])
        alarms.performTouchInput { click(center) }
        compose.onNodeWithTag("hibi-current-section").assert(hasText("Alarms")).assertIsDisplayed()
        assertPicker("Garden")
    }

    @Test fun rtlMirrorsNavigationAndTheVisibleNotesLabelIsTappable() {
        api.memberships[A] = "Garden"
        api.shoppingFixture = true
        navigation.write(ACCOUNT_1, HibiDestination(HibiSection.SHOPPING, A))
        showScreen(layoutDirection = LayoutDirection.Rtl)
        assertPicker("Garden")
        assertTrue(compose.activity.applicationInfo.flags and ApplicationInfo.FLAG_SUPPORTS_RTL != 0)

        fun centerX(tag: String) = compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot.center.x
        assertTrue(centerX("hibi-space-picker") > centerX("hibi-account"))
        assertTrue(centerX("hibi-shopping-actions-toggle") < centerX("hibi-sections-toggle"))
        compose.onNodeWithTag("hibi-sections-toggle").performClick()
        assertTrue(centerX("hibi-section-shopping") > centerX("hibi-section-alarms"))
        val notes = compose.onNodeWithTag("hibi-section-notes").assertIsDisplayed()
        val captionOffset = with(compose.density) { 8.dp.toPx() }
        notes.performTouchInput { click(center + Offset(0f, height / 2f + captionOffset)) }
        compose.onNodeWithTag("hibi-current-section").assertTextEquals("Notes")
        assertPicker("Garden")
    }

    @Test fun aSingleMembershipRotatesAndAnOutsideTapOnlyClosesTheWheel() {
        api.memberships[A] = "Garden"
        navigation.write(ACCOUNT_1, HibiDestination(HibiSection.NOTES, A))
        showScreen()
        assertPicker("Garden")
        picker().performClick()
        val space = compose.onNodeWithTag("hibi-space-$A").assertIsSelected()
        val before = space.fetchSemanticsNode().boundsInRoot.center
        val drag = with(compose.density) { Offset(-52.dp.toPx(), 40.dp.toPx()) }
        space.performTouchInput { swipe(start = center, end = center + drag) }
        val after = space.assertIsSelected().fetchSemanticsNode().boundsInRoot.center
        assertTrue((after - before).getDistance() > drag.getDistance() / 3)
        compose.onNodeWithTag("hibi-wheel-arc").performTouchInput { click(Offset(width * 0.9f, height * 0.85f)) }
        space.assertDoesNotExist()
        compose.onNodeWithTag("hibi-current-section").assertTextEquals("Notes")
        assertPicker("Garden")
    }

    @Test fun singleMembershipFadesAtBothArcEndsAndKeepsWrapping() {
        api.memberships[A] = "Garden"
        navigation.write(ACCOUNT_1, HibiDestination(HibiSection.NOTES, A))
        showScreen()
        assertPicker("Garden")
        picker().performClick()
        val wheel = compose.onNodeWithTag("hibi-wheel-arc")
        val space = compose.onNodeWithTag("hibi-space-$A").assertIsSelected()
        val wheelOrigin = wheel.fetchSemanticsNode().boundsInRoot.topLeft
        val initialCenter = space.fetchSemanticsNode().boundsInRoot.center - wheelOrigin
        val radius = with(compose.density) { 152.dp.toPx() }
        val dragRadius = with(compose.density) { 100.dp.toPx() }
        val sampleRadius = radius - with(compose.density) { 14.dp.toPx() }
        fun radial(angle: Int, distance: Float): Offset {
            val radians = Math.toRadians(angle.toDouble())
            return Offset(cos(radians).toFloat(), sin(radians).toFloat()) * distance
        }
        val pivot = initialCenter - radial(45, radius)
        fun point(angle: Int) = pivot + radial(angle, dragRadius)
        fun sample(angle: Int): Pair<Int, Int> = (pivot + radial(angle, sampleRadius)).let {
            it.x.roundToInt() to it.y.roundToInt()
        }
        val initial = wheel.captureToImage().toPixelMap()
        val (startX, startY) = sample(45)
        val solid = initial[startX, startY]
        fun checkOpacity(pointerAngle: Int, bubbleAngle: Int, opacity: Float) {
            wheel.performTouchInput { moveTo(point(pointerAngle)) }
            if (opacity == 1f) space.assertIsSelected() else space.assertDoesNotExist()
            val (x, y) = sample(bubbleAngle)
            val actual = wheel.captureToImage().toPixelMap()[x, y]
            val expected = lerp(initial[x, y], solid, opacity)
            assertEquals("red at $pointerAngle°", expected.red, actual.red, 0.08f)
            assertEquals("green at $pointerAngle°", expected.green, actual.green, 0.08f)
            assertEquals("blue at $pointerAngle°", expected.blue, actual.blue, 0.08f)
        }
        wheel.performTouchInput { down(point(45)) }
        checkOpacity(80, 80, 1f)
        checkOpacity(86, 86, 0.44f)
        checkOpacity(90, 90, 0f)
        checkOpacity(90, 0, 0f)
        checkOpacity(94, 4, 0.44f)
        checkOpacity(100, 10, 1f)
        checkOpacity(94, 4, 0.44f)
        checkOpacity(86, 86, 0.44f)
        checkOpacity(80, 80, 1f)
        wheel.performTouchInput {
            moveTo(point(45))
            up()
        }

        repeat(2) {
            for ((start, end) in listOf(0 to 90, 90 to 0)) {
                wheel.performTouchInput { swipe(start = point(start), end = point(end)) }
                val center = space.assertIsSelected().fetchSemanticsNode().boundsInRoot.center - wheelOrigin
                assertTrue((center - initialCenter).getDistance() <= 2f)
            }
        }
        // Releasing mid-fade restores a usable touch target instead of leaving it hidden.
        wheel.performTouchInput {
            down(point(45))
            moveTo(point(86))
        }
        space.assertDoesNotExist()
        wheel.performTouchInput { up() }
        space.assertIsSelected().assertIsDisplayed()
    }

    @Test fun wheelWrapKeepsMembershipSpacingWithoutMovingCommandsOrRefreshing() {
        api.memberships[A] = "Garden"
        api.memberships[B] = "Kitchen"
        api.shoppingFixture = true
        navigation.write(ACCOUNT_1, HibiDestination(HibiSection.SHOPPING, A))
        showScreen()
        assertPicker("Garden")
        waitForNode(shoppingRefreshAvailable)
        val shoppingReads = api.shoppingReads.get()
        val membershipReads = api.membershipReads.get()
        picker().performTouchInput { click(center) }
        val space = compose.onNodeWithTag("hibi-space-$A").assertIsSelected()
        val other = compose.onNodeWithTag("hibi-space-$B").assertIsDisplayed()
        val create = compose.onNodeWithTag("hibi-space-create").assertIsDisplayed()
        fun centerOf(node: SemanticsNodeInteraction) = node.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.center
        val oldCommand = centerOf(create)
        val initialGap = (centerOf(space) - centerOf(other)).getDistance()
        repeat(2) {
            val start = centerOf(space)
            val neighbor = centerOf(other)
            space.performTouchInput { swipe(start = center, end = center + (neighbor - start)) }
            val moved = centerOf(space)
            val wrapped = centerOf(other)
            assertTrue("The two memberships exchange sides after crossing the seam",
                (start.x - neighbor.x) * (moved.x - wrapped.x) < 0f)
            assertEquals("The gap stays fixed in both directions", initialGap, (moved - wrapped).getDistance(), 2f)
        }
        assertEquals(oldCommand, create.fetchSemanticsNode().boundsInRoot.center)
        pullShoppingRefresh()
        refreshIndicator().assertDoesNotExist()
        UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).pressBack()
        space.assertDoesNotExist()
        assertPicker("Garden")
        compose.runOnIdle {
            assertEquals(shoppingReads, api.shoppingReads.get())
            assertEquals(membershipReads, api.membershipReads.get())
        }
    }

    @Test fun captureShoppingAndSharedDialogSurfacesInLightAndDark() {
        api.memberships[A] = "Garden"
        api.shoppingFixture = true
        fun item(id: String, name: String, quantity: String, product: String? = null, note: String? = null) =
            JSONObject().put("id", id).put("name", name).put("quantity", quantity).put("note", note ?: JSONObject.NULL)
                .apply { product?.let { put("catalogProductId", it) } }
        api.extraItems = listOf(
            item("banana", "Bananas", "6 pieces", "bananas"),
            item("bread", "Pane integrale", "500 g", "wholegrain-bread"),
            item("broccoli", "Broccoli", "2 pieces", "broccoli", "For dinner"),
            item("berries", "Berries", "250 g", "berries"),
            item("manual", "Mill flour", "1 kg"),
        )
        val dark = mutableStateOf(false)
        val language = mutableStateOf("en")
        showScreen(systemDark = { dark.value }, shoppingLocale = language)
        assertPicker("Garden")
        val screen = compose.activity.windowManager.maximumWindowMetrics.bounds
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        for (night in listOf(false, true)) {
            compose.runOnIdle { dark.value = night }
            val mode = if (night) "dark" else "light"
            val cart = compose.onNodeWithTag("hibi-shopping-cart-$CART_B")
            cart.performClick()
            // Wait for the expanded content to draw before taking the full-window screenshot.
            compose.onNodeWithTag("hibi-shopping-item-icon-bread", useUnmergedTree = true)
                .assertIsDisplayed().captureToImage()
            captureVerificationImage("polish-cart-$mode", screen)
            cart.performClick()
            fun capture(name: String) {
                compose.onNode(isDialog()).assertIsDisplayed()
                device.waitForIdle(2_000)
                captureVerificationImage("polish-$name-$mode", screen)
                closeDialog()
            }
            compose.onNodeWithTag("hibi-shopping-actions-toggle").performClick()
            compose.onNodeWithTag("hibi-shopping-add-item").performClick()
            enter("hibi-shopping-item-name", "B")
            compose.onNodeWithTag("hibi-shopping-suggestions").assertIsDisplayed()
            capture("shopping")
            openSpaces("create")
            capture("space")
            compose.onNodeWithTag("hibi-account").performClick()
            compose.onNodeWithTag("hibi-open-theme").performClick()
            capture("theme")
            compose.onNodeWithTag("hibi-account").performClick()
            compose.onNodeWithTag("hibi-open-language").performClick()
            capture("language")
        }
    }

    @Test fun captureEnglishPlayListing() = capturePlayListing("en")

    @Test fun captureItalianPlayListing() = capturePlayListing("it")

    @Test fun capturePlayListingIcon() {
        val icon = compose.activity.getDrawable(R.mipmap.hibi_launcher) as AdaptiveIconDrawable
        val size = 512
        val inset = (size * AdaptiveIconDrawable.getExtraInsetFraction()).roundToInt()
        val image = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        icon.background.apply { setBounds(0, 0, size, size); draw(canvas) }
        icon.foreground.apply { setBounds(-inset, -inset, size + inset, size + inset); draw(canvas) }
        val directory = File(compose.activity.filesDir, "verification").apply { mkdirs() }
        File(directory, "play-icon.png").outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    private fun capturePlayListing(locale: String) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("hibiPlayCapture") == "true")
        val italian = locale == "it"
        val home = if (italian) "Casa" else "Home"
        val otherSpace = if (italian) "Amici" else "Friends"
        val market = if (italian) "Mercato" else "Market"
        api.memberships[A] = home
        api.memberships[B] = otherSpace
        api.shoppingFixture = true
        api.cartNames = mapOf(CART_A to (if (italian) "Supermercato" else "Supermarket"), CART_B to market)
        val note = if (italian) "Per la torta" else "For the pie"
        api.extraItems = listOf(
            Triple("wholegrain-bread", if (italian) "Pane integrale" else "Wholegrain bread", "500 g"),
            Triple("berries", if (italian) "Frutti di bosco" else "Berries", "250 g"),
            Triple("apples", if (italian) "Mela" else "Apple", if (italian) "4 pezzi" else "4 pieces"),
            Triple("carrots", if (italian) "Carote" else "Carrots", "1 kg"),
        ).map { (id, name, quantity) ->
            JSONObject().put("id", id).put("name", name).put("catalogProductId", id).put("quantity", quantity)
                .put("note", if (id == "apples") note else JSONObject.NULL)
        }
        navigation.write(ACCOUNT_1, HibiDestination(HibiSection.SHOPPING, A))
        val theme = HibiThemePreference(compose.activity, "test-hibi-play-listing").apply {
            select(ForestTheme)
            selectMode(HibiDisplayMode.LIGHT)
        }
        showScreen(fontScale = 1f, themePreference = theme, shoppingLocale = mutableStateOf(locale))
        assertPicker(home)
        val pixels = compose.onRoot().captureToImage().toPixelMap()
        assertEquals(ForestTheme.light.canvas, pixels[6, pixels.height / 2])
        compose.onNodeWithTag("hibi-current-section").assertTextEquals(if (italian) "Spesa" else "Shopping")
        val cart = waitForNode(hasTestTag("hibi-shopping-cart-$CART_B") and hasText(market)).assertIsDisplayed()
        fun capture(name: String, visible: SemanticsNodeInteraction) {
            visible.assertIsDisplayed().captureToImage()
            val metrics = compose.runOnIdle { compose.activity.windowManager.currentWindowMetrics }
            capturePlayStoreImage("play-$locale-$name", metrics)
        }

        picker().performClick()
        val friendSpace = compose.onNodeWithTag("hibi-space-$B").assert(hasContentDescription(otherSpace))
        capture("01-spaces", friendSpace)
        picker().performClick()
        compose.onNodeWithTag("hibi-space-$B").assertDoesNotExist()
        cart.performClick()
        compose.onNodeWithTag("hibi-shopping-item-icon-apples", useUnmergedTree = true).assertIsDisplayed()
        capture("02-list", compose.onNodeWithText(note, useUnmergedTree = true))

        compose.onNodeWithTag("hibi-shopping-actions-toggle").performClick()
        compose.onNodeWithTag("hibi-shopping-add-item").performClick()
        enter("hibi-shopping-item-name", if (italian) "Albi" else "Apri")
        val apricot = compose.onNodeWithTag("hibi-shopping-suggestion-apricot")
        capture("03-search", apricot)
        apricot.performClick()
        val preset = compose.onNodeWithTag("hibi-shopping-preset-0").assertTextEquals(if (italian) "6 pezzi" else "6 pieces")
            .assertIsDisplayed().performClick().assertIsSelected()
        capture("04-quantity", preset)
    }

    @Test fun themeChangesImmediatelyAndPersistsAcrossScreenRecreation() {
        api.memberships[A] = "Garden"
        navigation.write(ACCOUNT_1, HibiDestination(HibiSection.NOTES, A))
        val name = "test-hibi-appearance-${System.nanoTime()}"
        val preference = HibiThemePreference(compose.activity, name)
        assertEquals(HibiAppearance(TerraTheme, HibiDisplayMode.SYSTEM), preference.read())
        val raw = compose.activity.getSharedPreferences(name, Context.MODE_PRIVATE)
        raw.edit().putString("theme", "forest").putString("display_mode", "unsupported").apply()
        assertEquals(HibiAppearance(ForestTheme, HibiDisplayMode.SYSTEM), preference.read())
        raw.edit().remove("theme").apply()
        val systemDark = mutableStateOf(false)
        val screen = showScreen(themePreference = preference, systemDark = { systemDark.value })

        fun assertAppearance(theme: HibiTheme, dark: Boolean, dialog: Boolean = false) {
            val surface = if (dialog) compose.onNode(isDialog()) else compose.onRoot()
            val pixels = surface.captureToImage().toPixelMap()
            assertEquals(theme.colors(dark).canvas, pixels[6, pixels.height / 2])
            compose.runOnIdle {
                val window = compose.activity.window
                val bars = WindowCompat.getInsetsController(window, window.decorView)
                assertEquals("Status bar icon contrast", !dark, bars.isAppearanceLightStatusBars)
                assertEquals("Navigation bar icon contrast", !dark, bars.isAppearanceLightNavigationBars)
            }
        }
        fun openTheme() {
            compose.onNodeWithTag("hibi-account").performClick()
            compose.onNodeWithTag("hibi-open-theme").assertIsDisplayed().performClick()
        }
        fun palette(id: String) = compose.onNodeWithTag("hibi-theme-$id")
        fun mode(id: String) = compose.onNodeWithTag("hibi-mode-$id")
        fun choose(node: SemanticsNodeInteraction) =
            node.performScrollTo().performTouchInput { click(center) }.assertIsSelected()

        assertPicker("Garden")
        assertAppearance(TerraTheme, dark = false)
        openTheme()
        palette("terra").assertIsSelected()
        mode("system").assertIsSelected()
        choose(palette("forest"))
        mode("system").assertIsSelected()
        choose(mode("dark"))
        palette("forest").assertIsSelected()
        palette("terra").assertIsNotSelected()
        mode("system").assertIsNotSelected()
        mode("light").assertIsNotSelected()
        assertAppearance(ForestTheme, dark = true, dialog = true)
        captureVerificationImage("hibi-forest-theme-picker", compose.activity.windowManager.maximumWindowMetrics.bounds)
        closeDialog()
        assertAppearance(ForestTheme, dark = true)

        compose.runOnIdle { systemDark.value = true }
        openTheme()
        choose(mode("light"))
        palette("forest").assertIsSelected()
        assertAppearance(ForestTheme, dark = false, dialog = true)
        choose(palette("terra"))
        mode("light").assertIsSelected()
        choose(palette("forest"))
        closeDialog()
        assertEquals(HibiAppearance(ForestTheme, HibiDisplayMode.LIGHT), HibiThemePreference(compose.activity, name).read())
        screen.emulateSavedInstanceStateRestore()
        assertPicker("Garden")
        compose.onNodeWithTag("hibi-current-section").assertTextEquals("Notes")
        assertAppearance(ForestTheme, dark = false)
        openTheme()
        palette("forest").assertIsSelected()
        mode("light").assertIsSelected()
        choose(mode("system"))
        palette("forest").assertIsSelected()
        assertAppearance(ForestTheme, dark = true, dialog = true)
        closeDialog()
        compose.runOnIdle { systemDark.value = false }
        assertAppearance(ForestTheme, dark = false)
    }

    @Test fun accountWheelKeepsItsAnchorAndDoesNotExposeDiagnostics() {
        showScreen()
        val account = compose.onNodeWithTag("hibi-account")
        fun anchor() = account.fetchSemanticsNode().layoutInfo.coordinates.positionOnScreen()
        val closed = anchor()
        account.performTouchInput { click(center) }
        val signOut = compose.onNodeWithTag("hibi-sign-out").assertIsDisplayed()
        compose.onNodeWithText("Diagnostics").assertDoesNotExist()
        compose.onNodeWithText("Get server time").assertDoesNotExist()
        val expanded = anchor()
        assertEquals(closed.x, expanded.x, 1f)
        assertEquals(closed.y, expanded.y, 1f)
        val before = signOut.fetchSemanticsNode().boundsInRoot.center
        val step = with(compose.density) { 56.dp.toPx() }
        signOut.performTouchInput { swipe(start = center, end = center + Offset(step, step)) }
        val after = signOut.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.center
        assertTrue((after - before).getDistance() > step / 2)
        account.performTouchInput { click(center) }
        compose.onNodeWithTag("hibi-sign-out").assertDoesNotExist()
        compose.onNodeWithContentDescription("Account").assertIsDisplayed()
    }

    @Test fun accountDeletionCancelAndConfirmationUseTheSameNativeAction() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val language = instrumentation.targetContext.getSystemService(LocaleManager::class.java)
        val original = language.applicationLocales
        try {
            instrumentation.runOnMainSync { language.applicationLocales = LocaleList.forLanguageTags("en") }
            instrumentation.waitForIdleSync()
            val theme = HibiThemePreference(compose.activity, "deletion-appearance-${System.nanoTime()}")
            theme.select(ForestTheme)
            theme.selectMode(HibiDisplayMode.LIGHT)
            verifyNativeAccountDeletion(theme)
            assertEquals(HibiAppearance(ForestTheme, HibiDisplayMode.LIGHT), theme.read())
            assertEquals("en", language.applicationLocales.toLanguageTags())
        } finally {
            instrumentation.runOnMainSync { language.applicationLocales = original }
        }
    }

    private fun verifyNativeAccountDeletion(theme: HibiThemePreference) {
        val saved = HibiDestination(HibiSection.SHOPPING, null)
        navigation.write(ACCOUNT_1, saved)
        navigation.write(ACCOUNT_2, saved)
        showScreen(allowDeletion = true, themePreference = theme)
        val account = compose.onNodeWithTag("hibi-account")
        account.performClick()
        val positions = listOf("hibi-open-theme", "hibi-open-language", "hibi-sign-out", "hibi-delete-account").map { tag ->
            compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot.center.x
        }
        assertTrue(positions.zipWithNext().all { (a, b) -> a < b })
        val delete = compose.onNodeWithTag("hibi-delete-account")
        val confirm = compose.onNodeWithTag("hibi-confirm-delete-account")
        val initialBrowser = browser
        delete.performClick()
        confirm.assertIsDisplayed()
        compose.onNodeWithTag("hibi-dialog-dismiss").performClick()
        confirm.assertDoesNotExist()
        assertEquals(0, api.accountDeletions.get())
        account.performClick()
        delete.performClick()
        confirm.performClick()
        compose.onNodeWithText("Your Hibi account was deleted.").assertIsDisplayed()
        compose.onNodeWithText("Sign in").assertIsDisplayed()
        assertEquals(1, api.accountDeletions.get())
        assertEquals(initialBrowser, browser)
        assertEquals(null, navigation.read(ACCOUNT_1))
        assertEquals(saved, navigation.read(ACCOUNT_2))
    }

    @Test fun accountDeletionBackAndUnknownOutcomeAtLargeFontInDarkMode() {
        api.failAccountDeletion = true
        showScreen(fontScale = 1.6f, systemDark = { true }, allowDeletion = true)
        val account = compose.onNodeWithTag("hibi-account")
        account.performClick()
        val positions = listOf("hibi-open-theme", "hibi-open-language", "hibi-sign-out", "hibi-delete-account").map { tag ->
            compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot.center.y
        }
        assertTrue(positions.zipWithNext().all { (a, b) -> a < b })
        val delete = compose.onNodeWithTag("hibi-delete-account")
        val confirm = compose.onNodeWithTag("hibi-confirm-delete-account")
        val initialBrowser = browser
        delete.performTouchInput { click(center) }
        confirm.assertIsDisplayed()
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        assertTrue(device.wait(Until.hasObject(By.text("Delete your Hibi account?")), 5_000))
        assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodes(hasTestTag("hibi-confirm-delete-account")).fetchSemanticsNodes().isEmpty()
        }
        assertEquals(0, api.accountDeletions.get())
        account.performClick()
        delete.performTouchInput { click(center) }
        confirm.performClick()
        val unknown = compose.onNodeWithText("Hibi could not confirm deletion. Do not send another request; contact Hibi support.")
        unknown.assertIsDisplayed()
        confirm.assertDoesNotExist()
        compose.onNodeWithTag("hibi-dialog-dismiss").performClick()
        account.performClick()
        delete.performTouchInput { click(center) }
        unknown.assertIsDisplayed()
        confirm.assertDoesNotExist()
        assertEquals(1, api.accountDeletions.get())
        assertEquals(initialBrowser, browser)
    }

    private fun openSixItemWheel(): List<String> {
        val tags = (1..6).map { index ->
            val id = "10000000-0000-0000-0000-00000000000$index"
            api.memberships[id] = "Space $index"
            "hibi-space-$id"
        }
        showScreen()
        assertPicker("Choose space")
        picker().performClick()
        return tags
    }

    private fun assertWheelOrder(tags: List<String>, vararg visible: Int) {
        val xs = visible.map { compose.onNodeWithTag(tags[it - 1]).assertIsDisplayed().fetchSemanticsNode().boundsInRoot.center.x }
        assertTrue(xs.zipWithNext().all { (first, next) -> first > next })
        tags.filterIndexed { index, _ -> index + 1 !in visible }.forEach { compose.onNodeWithTag(it).assertDoesNotExist() }
    }

    @Test fun overflowWrapsBothWaysWithoutDragging() {
        val tags = openSixItemWheel()
        assertWheelOrder(tags, 1, 2, 3, 4)
        compose.onNodeWithText("Previous").performTouchInput { click(center) }
        assertWheelOrder(tags, 6, 1, 2, 3)
        compose.onNodeWithText("Next").performTouchInput { click(center) }
        assertWheelOrder(tags, 1, 2, 3, 4)
        compose.onNodeWithText("Next").performTouchInput { click(center) }
        assertWheelOrder(tags, 2, 3, 4, 5)
    }

    @Test fun overflowFollowsADragAndSettlesOnTheNextFourChoices() {
        val tags = openSixItemWheel()
        val middle = compose.onNodeWithTag(tags[2])
        fun dragToSlotOf(index: Int) {
            val neighbor = compose.onNodeWithTag(tags[index]).fetchSemanticsNode().boundsInRoot.center
            val delta = neighbor - middle.fetchSemanticsNode().boundsInRoot.center
            middle.performTouchInput { swipe(start = center, end = center + delta) }
        }
        dragToSlotOf(1)
        assertWheelOrder(tags, 2, 3, 4, 5)
        dragToSlotOf(3)
        assertWheelOrder(tags, 1, 2, 3, 4)
    }

    @Test fun destinationNeverRestoresAFormerMembership() {
        api.memberships[A] = "Garden"
        api.memberships[B] = "Kitchen"
        navigation.write(ACCOUNT_1, HibiDestination(HibiSection.NOTES, INVITE))
        showScreen()
        assertPicker("Choose space")
        compose.runOnIdle {
            assertEquals(null, auth.spaces?.view?.activeId)
            assertEquals(HibiDestination(HibiSection.NOTES, null), navigation.read(ACCOUNT_1))
        }
    }

    @Test fun inviteDraftIsNotSavedAndAccountChangeClearsSpaceState() {
        api.memberships[A] = "Garden"
        val savedState = showScreen()
        assertPicker("Garden")
        openSpaces("join")
        enter("hibi-invite-code", "unsubmitted-draft")
        savedState.emulateSavedInstanceStateRestore()
        assertPicker("Garden")
        openSpaces("join")
        compose.onNodeWithText("Confirm acceptance").performScrollTo().assertIsNotEnabled()
        closeDialog()
        openSpaces("invite")
        click("Create invitation")
        show(ISSUED_CODE)
        closeDialog()
        openSpaces("join")
        enter("hibi-invite-code", "second-unsubmitted-draft")
        val old = checkNotNull(auth.spaces)
        compose.runOnIdle { auth.signOut() }
        compose.runOnIdle {
            assertEquals(HibiSpacesView(), old.view)
            assertTrue(auth.spaces == null)
        }
        signIn()
        assertPicker("Choose space")
        openSpaces("join")
        compose.onNodeWithText(ISSUED_CODE).assertDoesNotExist()
        compose.onNodeWithText("Confirm acceptance").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(ACCOUNT_2, auth.spaces?.view?.accountId)
            assertEquals(0, api.accepts)
        }
    }

    private class HeldShoppingRead {
        private val started = CountDownLatch(1)
        private val resume = CountDownLatch(1)
        private val released = CountDownLatch(1)

        fun awaitStarted() = assertTrue("The Shopping read did not start", started.await(5, TimeUnit.SECONDS))
        fun release() = resume.countDown()
        fun awaitReleased() = assertTrue("The Shopping read did not resume", released.await(5, TimeUnit.SECONDS))

        fun hold() {
            started.countDown()
            try {
                check(resume.await(20, TimeUnit.SECONDS)) { "Timed out holding the Shopping fixture response" }
            } finally {
                released.countDown()
            }
        }
    }

    private class SpacesApi : HibiTransport {
        val memberships = linkedMapOf<String, String>()
        val membershipReads = AtomicInteger()
        val shoppingReads = AtomicInteger()
        val invitationReads = AtomicInteger()
        val accountDeletions = AtomicInteger()
        var failAccountDeletion = false
        var accepts = 0
        var leaves = 0
        var issues = 0
        var revocations = 0
        var pendingInvite = false
        var shoppingFixture = false
        var failShoppingLoad = false
        var showFirstCart = true
        @Volatile var firstItemName = "Mozzarella"
        var firstItemQuantity: String? = null
        var extraItems = emptyList<JSONObject>()
        var cartNames = mapOf(CART_A to "Esselunga", CART_B to "Amazon")
        var addedTo: String? = null
        val addedName: String? get() = addedItem?.getString("name")
        var cartDeletes = 0
        var cartMoves = 0
        var cartOrder = listOf(CART_A, CART_B)
        var failCartMove = false
        var itemAdds = 0
        var itemDeletes = 0
        private var addedItem: JSONObject? = null
        private var logins = 0
        private val heldShoppingRead = AtomicReference<HeldShoppingRead?>()

        fun holdNextShoppingRead() = HeldShoppingRead().also { check(heldShoppingRead.compareAndSet(null, it)) }

        override fun supportsOfflineAccess() = false
        override fun exchange(code: String, pending: PendingSignIn): HibiTokens = HibiTokens("fixture-${++logins}", 300_000)
        override fun refresh(credential: String): HibiTokens = error("Unexpected refresh")

        override fun api(access: String, call: HibiApiRequest): JSONObject = when (call.method to call.path) {
            "POST" to "/api/v1/account" -> JSONObject().put("account_id", if (logins == 1) ACCOUNT_1 else ACCOUNT_2)
            "DELETE" to "/api/v1/account" -> {
                check(call.body == null && call.success == 204)
                accountDeletions.incrementAndGet()
                if (failAccountDeletion) throw java.io.IOException()
                JSONObject()
            }
            "GET" to "/api/v1/spaces" -> JSONObject().put("spaces", JSONArray().also { list ->
                membershipReads.incrementAndGet()
                if (logins == 1) memberships.forEach { (id, name) -> list.put(space(id, name)) }
            })
            "POST" to "/api/v1/spaces" -> space(A, checkNotNull(call.body).getString("name")).also {
                memberships[A] = it.getString("name")
            }
            "GET" to "/api/v1/spaces/$A" -> space(A, memberships.getValue(A))
            "GET" to "/api/v1/spaces/$B" -> space(B, memberships.getValue(B))
            "GET" to "/api/v1/spaces/$A/invitations", "GET" to "/api/v1/spaces/$B/invitations" ->
                JSONObject().put("invitations", JSONArray().also {
                    invitationReads.incrementAndGet()
                    if (pendingInvite) it.put(invite())
                })
            "GET" to "/api/v1/spaces/$A/shopping/carts" -> {
                shoppingReads.incrementAndGet()
                if (failShoppingLoad) throw HibiApiFailure(hibiApiError(503, "unavailable"))
                JSONObject().put("carts", JSONArray().also { list ->
                    if (shoppingFixture) cartOrder.forEach { id ->
                        if (id == CART_A && (!showFirstCart || cartDeletes > 0)) return@forEach
                        val first = if (id == CART_A && itemDeletes == 0) item(ITEM_A, firstItemName, firstItemQuantity) else null
                        list.put(cart(id, cartNames.getValue(id), first).apply {
                            val items = getJSONArray("items")
                            if (addedTo == id) items.put(addedItem)
                            if (id == CART_B) extraItems.forEach { items.put(it) }
                        })
                    }
                }).also { heldShoppingRead.getAndSet(null)?.hold() }
            }
            "GET" to "/api/v1/spaces/$B/shopping/carts" -> JSONObject().put("carts", JSONArray()).also {
                shoppingReads.incrementAndGet()
            }
            "PUT" to "/api/v1/spaces/$A/shopping/carts/$CART_A/position",
            "PUT" to "/api/v1/spaces/$A/shopping/carts/$CART_B/position" -> {
                if (failCartMove) throw HibiApiFailure(hibiApiError(503, "unavailable"))
                val id = call.path.substringBeforeLast('/').substringAfterLast('/')
                val after = checkNotNull(call.body).let { if (it.isNull("afterCartId")) null else it.getString("afterCartId") }
                cartOrder = (cartOrder - id).toMutableList().apply { add(if (after == null) 0 else indexOf(after) + 1, id) }
                cartMoves++
                JSONObject()
            }
            "POST" to "/api/v1/spaces/$A/shopping/carts/$CART_A/items",
            "POST" to "/api/v1/spaces/$A/shopping/carts/$CART_B/items" ->
                item(ITEM_B, checkNotNull(call.body).getString("name")).also {
                    itemAdds++
                    addedTo = call.path.substringBeforeLast('/').substringAfterLast('/')
                    addedItem = it
                }
            "DELETE" to "/api/v1/spaces/$A/shopping/carts/$CART_A" -> JSONObject().also { cartDeletes++ }
            "DELETE" to "/api/v1/spaces/$A/shopping/carts/$CART_A/items/$ITEM_A" -> JSONObject().also { itemDeletes++ }
            "POST" to "/api/v1/spaces/$A/invitations" -> invite().put("code", ISSUED_CODE).also {
                issues++
                pendingInvite = true
            }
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
        private fun cart(id: String, name: String, item: JSONObject?) = space(id, name).put(
            "items", JSONArray().also { if (item != null) it.put(item) },
        )
        private fun item(id: String, name: String, quantity: String? = null) =
            space(id, name).put("quantity", quantity ?: JSONObject.NULL).put("note", JSONObject.NULL)
        private fun invite() = JSONObject().put("id", INVITE).put("expires_at", "2026-12-14T12:34:56Z")
    }

    private companion object {
        const val ACCOUNT_1 = "00000000-0000-0000-0000-000000000001"
        const val ACCOUNT_2 = "00000000-0000-0000-0000-000000000002"
        const val A = "10000000-0000-0000-0000-000000000001"
        const val B = "10000000-0000-0000-0000-000000000002"
        const val INVITE = "20000000-0000-0000-0000-000000000001"
        const val CART_A = "30000000-0000-0000-0000-000000000001"
        const val CART_B = "30000000-0000-0000-0000-000000000002"
        const val ITEM_A = "40000000-0000-0000-0000-000000000001"
        const val ITEM_B = "40000000-0000-0000-0000-000000000002"
        const val ISSUED_CODE = "synthetic-share-code"
    }
}

internal class TestHibiNavigationStore : HibiNavigationStore {
    private val destinations = mutableMapOf<String, HibiDestination>()

    override fun read(accountId: String): HibiDestination? = destinations[accountId]

    override fun write(accountId: String, destination: HibiDestination) {
        destinations[accountId] = destination
    }

    override fun clear(accountId: String) {
        destinations.remove(accountId)
    }
}
