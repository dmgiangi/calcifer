package io.calcifer.hibi.demo

import android.content.pm.ApplicationInfo
import android.net.Uri
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.click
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
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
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
    private val navigation = TestHibiNavigationStore()
    private var browser: Uri? = null
    private var shared: String? = null

    private fun showScreen(
        fontScale: Float? = null, themePreference: HibiThemePreference? = null,
        layoutDirection: LayoutDirection? = null, beforeSignIn: () -> Unit = {},
    ): StateRestorationTester {
        // MainActivity has already installed its content; replace it just as HibiAuthTest does.
        val contentRule = object : ComposeContentTestRule by compose {
            override fun setContent(composable: @Composable () -> Unit) {
                compose.runOnIdle { compose.activity.setContent(content = composable) }
            }
        }
        val tester = StateRestorationTester(contentRule)
        tester.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides if (fontScale == null) density else Density(density.density, fontScale),
                LocalLayoutDirection provides (layoutDirection ?: LocalLayoutDirection.current),
            ) {
                HibiScreen(auth, shareInvite = { shared = it }, navigation = navigation,
                    themePreference = themePreference) { browser = it }
            }
        }
        beforeSignIn()
        signIn()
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

    private fun picker() = compose.onNodeWithTag("hibi-space-picker")

    private fun assertPicker(label: String) {
        val tag = if (label == "Choose space") "hibi-space-picker" else "hibi-current-space"
        val matcher = hasTestTag(tag) and hasText(label)
        compose.waitUntil(timeoutMillis = 5_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().size == 1 }
        compose.onNode(matcher).assertIsDisplayed()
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

    @Test fun shoppingExpandsInlineAndAddsToTheOpenCart() {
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
        enter("hibi-shopping-item-name", "Coffee")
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

    @Test fun shoppingWithoutAnOpenCartRequiresADestinationInTheSameForm() {
        api.memberships[A] = "Garden"
        api.shoppingFixture = true
        showScreen()
        assertPicker("Garden")

        compose.onNodeWithTag("hibi-shopping-actions-toggle").performClick()
        compose.onNodeWithTag("hibi-shopping-add-item").performClick()
        enter("hibi-shopping-item-name", "Coffee")
        val submit = compose.onNodeWithTag("hibi-shopping-submit")
        submit.performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("hibi-shopping-cart-destination").performScrollTo().performClick()
        compose.onNodeWithTag("hibi-shopping-choose-$CART_B").performScrollTo().performClick()
        submit.performScrollTo().performClick()
        compose.runOnIdle { assertEquals(CART_B, api.addedTo) }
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

    @Test fun longPressDoesNotDeleteUntilCartRemovalIsConfirmed() {
        api.memberships[A] = "Garden"
        api.shoppingFixture = true
        showScreen()
        assertPicker("Garden")
        val cart = compose.onNodeWithTag("hibi-shopping-cart-$CART_A")
        cart.performTouchInput { longClick(center) }
        compose.runOnIdle { assertEquals(0, api.cartDeletes) }
        compose.onNodeWithText("Delete cart").performClick()
        compose.runOnIdle { assertEquals(0, api.cartDeletes) }
        compose.onNodeWithTag("hibi-shopping-confirm-delete").performClick()
        cart.assertDoesNotExist()
        compose.onNodeWithTag("hibi-shopping-cart-$CART_B").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, api.cartDeletes) }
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
        openSpaces("refresh")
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
        val cartsLeft = compose.onNodeWithText("Carts").assertIsDisplayed().fetchSemanticsNode().boundsInRoot.left
        val gutter = with(compose.density) { 12.dp.roundToPx() }.toFloat()
        assertEquals(rootLeft + leftInset + gutter, cartsLeft, 1f)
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
                "Account" -> "hibi-open-theme" to "hibi-sign-out"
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
                val originalGap = 2 * radius * kotlin.math.sin(13 * Math.PI / 180).toFloat()
                assertEquals("$label keeps the original angular spacing", originalGap, (first - second).getDistance(), 2f)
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
        retry.assertTextEquals("Refresh carts")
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

    @Test fun wheelDragMovesMembershipsAtFixedSpacingWithoutMovingCommands() {
        api.memberships[A] = "Garden"
        api.memberships[B] = "Kitchen"
        navigation.write(ACCOUNT_1, HibiDestination(HibiSection.NOTES, A))
        showScreen()
        assertPicker("Garden")
        picker().performTouchInput { click(center) }
        val space = compose.onNodeWithTag("hibi-space-$A").assertIsSelected()
        val other = compose.onNodeWithTag("hibi-space-$B").assertIsDisplayed()
        val create = compose.onNodeWithTag("hibi-space-create").assertIsDisplayed()
        fun spaceCenter() = space.fetchSemanticsNode().boundsInRoot.center
        fun gap() = (spaceCenter() - other.fetchSemanticsNode().boundsInRoot.center).getDistance()
        val oldCenter = spaceCenter()
        val oldCommand = create.fetchSemanticsNode().boundsInRoot.center
        val oldGap = gap()
        val dx = with(compose.density) { 52.dp.toPx() }
        val dy = with(compose.density) { 40.dp.toPx() }
        space.performTouchInput { swipe(start = center, end = center + Offset(-dx, dy)) }
        space.assertIsDisplayed()
        assertTrue((spaceCenter() - oldCenter).getDistance() > dy / 2)
        assertEquals(oldGap, gap(), 2f)
        assertEquals(oldCommand, create.fetchSemanticsNode().boundsInRoot.center)
        UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).pressBack()
        space.assertDoesNotExist()
        assertPicker("Garden")
    }

    @Test fun themeChangesImmediatelyAndPersistsAcrossScreenRecreation() {
        api.memberships[A] = "Garden"
        navigation.write(ACCOUNT_1, HibiDestination(HibiSection.NOTES, A))
        val name = "test-hibi-appearance-${System.nanoTime()}"
        val preference = HibiThemePreference(compose.activity, name)
        val screen = showScreen(themePreference = preference)
        assertPicker("Garden")
        fun canvasPixel() = compose.onRoot().captureToImage().toPixelMap().let { it[6, it.height / 2] }
        val before = canvasPixel()
        val dark = before == TerraTheme.dark.canvas
        assertEquals(TerraTheme.colors(dark).canvas, before)
        fun openTheme() {
            compose.onNodeWithTag("hibi-account").performClick()
            compose.onNodeWithTag("hibi-open-theme").assertIsDisplayed().performClick()
        }
        openTheme()
        compose.onNodeWithTag("hibi-theme-terra").assertIsSelected()
        compose.onNodeWithTag("hibi-theme-forest").performTouchInput { click(center) }.assertIsSelected()
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        device.waitForIdle(2_000)
        captureVerificationImage("hibi-forest-theme-picker", compose.activity.windowManager.maximumWindowMetrics.bounds)
        compose.onNodeWithText("Done").performClick()
        assertEquals(ForestTheme.colors(dark).canvas, canvasPixel())
        assertEquals(ForestTheme, HibiThemePreference(compose.activity, name).read())
        screen.emulateSavedInstanceStateRestore()
        assertPicker("Garden")
        compose.onNodeWithTag("hibi-current-section").assertTextEquals("Notes")
        assertEquals(ForestTheme.colors(dark).canvas, canvasPixel())
        openTheme()
        compose.onNodeWithTag("hibi-theme-forest").assertIsSelected()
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

    private class SpacesApi : HibiTransport {
        val memberships = linkedMapOf<String, String>()
        var accepts = 0
        var leaves = 0
        var issues = 0
        var revocations = 0
        var shoppingFixture = false
        var failShoppingLoad = false
        var addedTo: String? = null
        val addedName: String? get() = addedItem?.getString("name")
        var cartDeletes = 0
        private var addedItem: JSONObject? = null
        private var logins = 0
        private var pendingInvite = false

        override fun supportsOfflineAccess() = false
        override fun exchange(code: String, pending: PendingSignIn): HibiTokens = HibiTokens("fixture-${++logins}", 300_000)
        override fun refresh(credential: String): HibiTokens = error("Unexpected refresh")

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
            "GET" to "/api/v1/spaces/$A/shopping/carts" -> {
                if (failShoppingLoad) throw HibiApiFailure(hibiApiError(503, "unavailable"))
                JSONObject().put("carts", JSONArray().also { list ->
                    if (shoppingFixture) {
                        if (cartDeletes == 0) list.put(cart(CART_A, "Esselunga", item(ITEM_A, "Mozzarella")))
                        list.put(cart(CART_B, "Amazon", addedItem))
                    }
                })
            }
            "GET" to "/api/v1/spaces/$B/shopping/carts" -> JSONObject().put("carts", JSONArray())
            "POST" to "/api/v1/spaces/$A/shopping/carts/$CART_B/items" ->
                item(ITEM_B, checkNotNull(call.body).getString("name")).also {
                    addedTo = CART_B
                    addedItem = it
                }
            "DELETE" to "/api/v1/spaces/$A/shopping/carts/$CART_A" -> JSONObject().also { cartDeletes++ }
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
        private fun item(id: String, name: String) = space(id, name).put("quantity", JSONObject.NULL).put("note", JSONObject.NULL)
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
}
