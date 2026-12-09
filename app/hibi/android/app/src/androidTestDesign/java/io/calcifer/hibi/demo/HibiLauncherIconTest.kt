package io.calcifer.hibi.demo

import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.drawable.AdaptiveIconDrawable
import android.view.WindowInsets
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HibiLauncherIconTest {
    @get:Rule val compose = createAndroidComposeRule<HibiPreviewActivity>()

    @Test fun designLauncherUsesSogliaAndOpensSampleShopping() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(context.packageName)
        val entries = context.packageManager.queryIntentActivities(launcher, PackageManager.ResolveInfoFlags.of(0))
        val entry = entries.single()
        assertEquals(HibiPreviewActivity::class.java.name, entry.activityInfo.name)
        assertEquals("Hibi Design", entry.loadLabel(context.packageManager).toString())
        assertEquals(R.mipmap.hibi_launcher, entry.iconResource)
        val icon = entry.loadIcon(context.packageManager) as AdaptiveIconDrawable
        assertNotNull(icon.background)
        assertNotNull(icon.foreground)
        assertNotNull(icon.monochrome)
        waitForSampleShopping()
        compose.onNodeWithText("Demo Home").assertIsDisplayed()
    }

    @Test fun designLauncherShowsFeedbackWhenPullingToRefresh() {
        waitForSampleShopping()
        val tag = "hibi-refresh-indicator"
        val indicator = compose.onNodeWithTag(tag)
        val distance = with(compose.density) { 115.dp.toPx() }
        indicator.assertDoesNotExist()
        compose.onNodeWithTag("hibi-current-section").performTouchInput {
            swipe(start = center, end = center + Offset(0f, distance))
        }
        indicator.assertIsDisplayed().assertTextEquals("Refreshing…")
        compose.onNodeWithText("Groceries").assertIsDisplayed()
        compose.waitUntil(timeoutMillis = 5_000) { compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("Groceries").assertIsDisplayed()
    }

    private fun waitForSampleShopping() {
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodes(hasText("Groceries")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Groceries").assertIsDisplayed()
    }
}

@RunWith(AndroidJUnit4::class)
class HibiShoppingRefreshVisualTest {
    @get:Rule val compose = createAndroidComposeRule<HibiPreviewActivity>()

    @Test fun terraLight() = captureShopping(TerraTheme, dark = false)
    @Test fun terraDark() = captureShopping(TerraTheme, dark = true)
    @Test fun forestLight() = captureShopping(ForestTheme, dark = false)
    @Test fun forestDark() = captureShopping(ForestTheme, dark = true)
    @Test fun forestLargeText() = captureShopping(ForestTheme, dark = false, fontScale = 2f)

    private fun captureShopping(theme: HibiTheme, dark: Boolean, fontScale: Float = 1f) {
        val space = HibiSpace("10000000-0000-0000-0000-000000000001", "Demo Home")
        val view = HibiSpacesView(memberships = listOf(space), activeId = space.id)
        val listRequest = HibiApiRequest.shoppingCarts(space.id)
        val initialLoad = CompletableDeferred<Unit>()
        val shopping = HibiShopping(space.id) { request ->
            check(request.method == listRequest.method && request.path == listRequest.path)
            initialLoad.await()
            JSONObject("""
                {"carts":[
                    {"id":"groceries","name":"Groceries","items":[
                        {"id":"coffee","name":"Coffee","quantity":"2 bags"},
                        {"id":"dinner","name":"Mozzarella, sun-dried tomatoes and fresh basil","quantity":"1 pack"}
                    ]},
                    {"id":"household","name":"Household","items":[]}
                ]}
            """.trimIndent())
        }
        val reload = CompletableDeferred<Boolean>()
        compose.runOnIdle {
            compose.activity.setContent {
                val nightMode = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                val configuration = Configuration(LocalConfiguration.current).apply {
                    uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightMode
                    this.fontScale = fontScale
                }
                CompositionLocalProvider(
                    LocalHibiTheme provides theme,
                    LocalConfiguration provides configuration,
                    LocalDensity provides Density(LocalDensity.current.density, fontScale),
                ) {
                    HibiSectionScreen(
                        view = view, section = HibiSection.SHOPPING, shopping = shopping,
                        onSection = {}, onSpace = {}, onSpaceAction = {},
                        reloadMemberships = { reload.await() }, refreshBlocked = false,
                        onTheme = {}, onSignOut = {},
                    )
                }
            }
        }

        val cart = compose.onNodeWithTag("hibi-shopping-cart-groceries")
        val product = compose.onNodeWithTag("hibi-shopping-item-dinner")
        val indicator = compose.onNodeWithTag("hibi-refresh-indicator")
        val mode = if (dark) "dark" else "light"
        val font = if (fontScale > 1f) "-large-font" else ""
        val name = "hibi-shopping-${theme.id}-$mode$font"
        try {
            indicator.assertIsDisplayed().assertTextEquals("Loading…")
            cart.assertDoesNotExist()
            assertShoppingHeader(progressLabel = "Loading…")
            captureShoppingImage("$name-loading")
        } finally {
            compose.runOnIdle { initialLoad.complete(Unit) }
        }
        cart.assertIsDisplayed().performClick()
        product.assertIsDisplayed()
        indicator.assertDoesNotExist()
        val restingHeadingTop = assertShoppingHeader()
        captureShoppingImage(name)

        try {
            val distance = with(compose.density) { 115.dp.toPx() }
            val title = compose.onNodeWithTag("hibi-current-section")
            title.performTouchInput {
                down(center)
                repeat(5) { moveBy(Offset(0f, distance / 5f)) }
            }
            assertShoppingHeader(progressLabel = "Release to refresh")
            indicator.assertDoesNotExist()
            captureShoppingImage("$name-ready")
            title.performTouchInput { up() }
            indicator.assertIsDisplayed().assertTextEquals("Refreshing…")
            product.assertIsDisplayed()
            assertTrue(assertShoppingHeader(progressLabel = "Refreshing…") > restingHeadingTop)
            captureShoppingImage("$name-refreshing")
        } finally {
            compose.runOnIdle { reload.complete(true) }
        }
        indicator.assertDoesNotExist()
        assertEquals(restingHeadingTop, assertShoppingHeader(), 1f)
    }

    private fun assertShoppingHeader(progressLabel: String? = null): Float {
        val space = compose.onNodeWithTag("hibi-current-space").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val title = compose.onNodeWithTag("hibi-current-section").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val heading = compose.onNodeWithText("Carts").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals(title.center.x, space.center.x, 1f)
        assertEquals(title.center.x, heading.center.x, 1f)
        assertTrue(space.bottom <= title.top)
        if (progressLabel == null) {
            assertTrue(title.bottom < heading.top)
        } else {
            val progress = compose.onNodeWithText(progressLabel).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(title.bottom < progress.top && progress.bottom < heading.top)
        }
        compose.onNodeWithContentDescription("2 carts").assertDoesNotExist()
        return heading.top
    }

    private fun captureShoppingImage(name: String) {
        compose.waitForIdle()
        val window = compose.activity.windowManager.currentWindowMetrics
        val insets = window.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
        )
        val bounds = Rect(window.bounds).apply { inset(insets.left, insets.top, insets.right, insets.bottom) }
        captureVerificationImage(name, bounds)
    }
}
