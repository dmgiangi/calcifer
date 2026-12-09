package io.calcifer.hibi.demo

import android.app.LocaleManager
import android.content.Intent
import android.graphics.drawable.AdaptiveIconDrawable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HelloActivityTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun showsExpectedHibiWithLauncherLabel() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val locale = offlineWidgetLocale()
        compose.onNodeWithText("Hibi").assertIsDisplayed()
        val button = compose.onNodeWithText(locale.signIn).assertIsDisplayed().assertIsEnabled().assertHasClickAction()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        val bounds = button.fetchSemanticsNode().boundsInRoot
        val minTouch = with(compose.density) { 48.dp.roundToPx() }
        assertTrue("Sign-in button is smaller than the 48 dp touch target",
            bounds.width >= minTouch && bounds.height >= minTouch)
        for (text in listOf(locale.tagline, locale.signIn, locale.browserHint)) {
            compose.onNodeWithText(text, useUnmergedTree = true).assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { action ->
                    val layouts = mutableListOf<TextLayoutResult>()
                    assertTrue(action(layouts))
                    val layout = layouts.single()
                    assertTrue("Localized text does not fit: $text", (0 until layout.lineCount).all { line ->
                        !layout.isLineEllipsized(line) &&
                            layout.getLineRight(line) - layout.getLineLeft(line) <= layout.size.width + 1f
                    })
                }
        }
        OfflineWidgetLocale.entries.forEach { compose.onNodeWithText(it.greeting).assertDoesNotExist() }
        val manager = context.packageManager
        val launcher = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(context.packageName)
        val activity = requireNotNull(manager.resolveActivity(launcher, 0))
        assertEquals("Hibi", activity.loadLabel(manager).toString())
        assertEquals(MainActivity::class.java.name, activity.activityInfo.name)
        assertEquals(R.mipmap.hibi_launcher, activity.iconResource)
        val icon = activity.loadIcon(manager) as AdaptiveIconDrawable
        assertNotNull(icon.background)
        assertNotNull(icon.foreground)
        assertNotNull(icon.monochrome)
        captureVerificationImage("app")
    }
}

private const val OFFLINE_WIDGET_APP = "io.calcifer.hibi.demo.fixture"

internal enum class OfflineWidgetLocale(
    val tag: String, val tagline: String, val signIn: String, val browserHint: String, val greeting: String,
    val widgetMenu: String, val widgetSearch: String, val addWidget: String,
) {
    ENGLISH(
        "en-US", "Your shared spaces, all in one place.", "Sign in", "Sign-in opens in your browser.",
        "Hello World", "Widgets", "Search", "Add Hibi widget",
    ),
    ITALIAN(
        "it-IT", "Tutti i tuoi spazi condivisi, in un unico posto.", "Accedi", "L’accesso si apre nel browser.",
        "Ciao mondo", "Widget", "Cerca", "Aggiungi widget Hibi",
    ),
}

internal fun offlineWidgetLocale(): OfflineWidgetLocale {
    val tag = InstrumentationRegistry.getArguments().getString("hibiWidgetLocale") ?: OfflineWidgetLocale.ENGLISH.tag
    val locale = checkNotNull(OfflineWidgetLocale.entries.singleOrNull { it.tag == tag }) { "Unsupported widget locale" }
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    assertEquals(OFFLINE_WIDGET_APP, context.packageName)
    val manager = checkNotNull(context.getSystemService(LocaleManager::class.java))
    assertEquals("Wrong Android system locale for offline verification", tag, manager.systemLocales[0]?.toLanguageTag())
    assertTrue("Hibi must follow the system locale for offline verification", manager.applicationLocales.isEmpty)
    return locale
}
