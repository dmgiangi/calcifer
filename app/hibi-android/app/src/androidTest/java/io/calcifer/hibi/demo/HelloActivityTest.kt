package io.calcifer.hibi.demo

import android.content.Intent
import android.graphics.drawable.AdaptiveIconDrawable
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HelloActivityTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun showsExpectedHibiWithLauncherLabel() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals(OFFLINE_WIDGET_APP, context.packageName)
        compose.onNodeWithText("Hibi").assertIsDisplayed()
        compose.onNodeWithText("Sign in").assertIsDisplayed().assertHasClickAction()
        compose.onNodeWithText("Sign-in opens in your browser.").assertIsDisplayed()
        compose.onNodeWithText("Hello World").assertDoesNotExist()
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

internal const val OFFLINE_WIDGET_APP = "io.calcifer.hibi.demo.fixture"
