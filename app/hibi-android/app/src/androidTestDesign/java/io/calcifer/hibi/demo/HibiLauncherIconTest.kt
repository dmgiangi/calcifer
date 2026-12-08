package io.calcifer.hibi.demo

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.AdaptiveIconDrawable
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
