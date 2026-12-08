package io.calcifer.hibi.demo

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.AdaptiveIconDrawable
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HibiLauncherIconTest {
    @Test fun bothDesignLauncherEntriesUseSogliaWithThemedIconSupport() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(context.packageName)
        val entries = context.packageManager.queryIntentActivities(launcher, PackageManager.ResolveInfoFlags.of(0))
        assertEquals(setOf("Hibi Design", "Hibi UI Preview"), entries.map { it.loadLabel(context.packageManager).toString() }.toSet())
        for (entry in entries) {
            assertEquals(R.mipmap.hibi_launcher, entry.iconResource)
            val icon = entry.loadIcon(context.packageManager) as AdaptiveIconDrawable
            assertNotNull(icon.background)
            assertNotNull(icon.foreground)
            assertNotNull(icon.monochrome)
        }
    }
}
