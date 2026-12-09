package io.calcifer.hibi.demo

import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.drawable.AdaptiveIconDrawable
import android.view.WindowInsets
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
        compose.onNodeWithText("Demo Home").assertIsDisplayed()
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
        val shopping = HibiShopping(space.id) { request ->
            check(request.method == listRequest.method && request.path == listRequest.path)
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

        compose.onNodeWithTag("hibi-shopping-cart-groceries").assertIsDisplayed().performClick()
        val product = compose.onNodeWithTag("hibi-shopping-item-dinner")
        val indicator = compose.onNodeWithTag("hibi-refresh-indicator")
        product.assertIsDisplayed()
        indicator.assertDoesNotExist()
        val mode = if (dark) "dark" else "light"
        val font = if (fontScale > 1f) "-large-font" else ""
        val name = "hibi-shopping-${theme.id}-$mode$font"
        captureShoppingImage(name)

        try {
            compose.onNodeWithTag("hibi-shopping-actions-toggle").performClick()
            compose.onNodeWithTag("hibi-shopping-user-refresh").assertIsDisplayed().performClick()
            indicator.assertIsDisplayed().assertTextEquals("Refreshing…")
            product.assertIsDisplayed()
            captureShoppingImage("$name-refreshing")
        } finally {
            compose.runOnIdle { reload.complete(true) }
        }
        indicator.assertDoesNotExist()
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
