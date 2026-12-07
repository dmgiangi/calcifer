package io.calcifer.hibi.demo

import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HelloActivityTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun showsHelloWorldWithHibiLauncherLabel() {
        compose.onNodeWithText("Hello World").assertIsDisplayed()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = context.packageManager
        val launcher = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(context.packageName)
        val activity = requireNotNull(manager.resolveActivity(launcher, 0))
        assertEquals("Hibi", activity.loadLabel(manager).toString())
        captureVerificationImage("app")
    }
}
