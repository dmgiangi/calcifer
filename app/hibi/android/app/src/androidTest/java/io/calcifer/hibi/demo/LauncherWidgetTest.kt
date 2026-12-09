package io.calcifer.hibi.demo

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LauncherWidgetTest {
    @Test fun addsWidgetAndOpensActivity() {
        val home = WidgetHome(offlineWidgetLocale())
        home.openLauncher()
        home.addWidget()
        val bounds = home.widgetBounds()
        // Keep the crop inside the opaque card, excluding round corners and wallpaper.
        captureVerificationImage("widget", Rect(bounds).apply { inset(32, 32) })
        home.tapAndVerifyActivity(bounds)
    }
}

@RunWith(AndroidJUnit4::class)
class PlacedWidgetTest {
    // Run only after replacing the APK; never opens the picker or adds a new instance.
    @Test fun existingWidgetOpensActivity() {
        val home = WidgetHome(offlineWidgetLocale())
        home.openLauncher()
        home.tapAndVerifyActivity(home.widgetBounds())
    }
}

private class WidgetHome(private val locale: OfflineWidgetLocale) {
    private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).apply {
        setCompressedLayoutHierarchy(false)
    }
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.packageName

    fun openLauncher() {
        device.pressHome()
        find(By.res(LAUNCHER, "workspace"), "Pixel Launcher workspace")
    }

    fun addWidget() {
        val width = device.displayWidth
        val height = device.displayHeight
        // The center is unoccupied on the clean Pixel Launcher workspace.
        assertTrue(device.swipe(width / 2, height / 2, width / 2, height / 2, 100))
        find(By.text(locale.widgetMenu).pkg(LAUNCHER), "Widgets menu item").click()
        val search = if (Build.VERSION.SDK_INT == 36) {
            By.res(LAUNCHER, "widgets_search_bar_edit_text")
        } else {
            By.desc(locale.widgetSearch).pkg(LAUNCHER)
        }
        find(search, "widget search").click()
        val editor = By.clazz("android.widget.EditText").pkg(LAUNCHER)
        find(editor.focused(true), "focused widget search field")
        device.executeShellCommand("input text Hibi")
        val appRow = if (Build.VERSION.SDK_INT == 36) {
            By.res(LAUNCHER, "app_title").text("Hibi")
        } else {
            By.clazz("android.widget.TextView").pkg(LAUNCHER).text("Hibi")
        }
        find(appRow, "Hibi widget picker row")
        device.pressBack() // Hide the keyboard before expanding the result.
        find(appRow, "Hibi widget picker row").click()
        val picker = if (Build.VERSION.SDK_INT == 36) LAUNCHER else "com.android.launcher3.widgetpicker"
        find(By.res(picker, "widget_preview"), "Hibi widget preview").click()
        if (Build.VERSION.SDK_INT == 36) {
            find(By.desc(locale.addWidget).pkg(LAUNCHER), "Add Hibi widget button").click()
        } else {
            // UI Automator 2.3 does not reliably find the virtual Add button in this picker.
            // The pinned API 37 picker centers it in the selected widget's details row.
            val bounds = find(By.res(picker, "widget_details"), "expanded Hibi widget details").visibleBounds
            assertTrue(device.click(bounds.centerX(), bounds.centerY()))
        }
        find(By.res(LAUNCHER, "workspace"), "workspace after adding Hibi")
    }

    fun widgetBounds(): Rect {
        val greeting = By.text(locale.greeting).pkg(app)
        val host = By.clazz("com.android.launcher3.widget.LauncherAppWidgetHostView").hasDescendant(greeting)
        // Glance can replace its RemoteViews while the launcher animates the new widget.
        // Re-query rather than retaining a transient accessibility node.
        val bounds = device.wait(Condition<UiDevice, Rect?> { current ->
            try {
                val widget = current.findObject(host)
                val label = widget?.findObject(greeting)?.visibleBounds
                widget?.visibleBounds?.takeIf { label != null && !label.isEmpty && it.contains(label) }
            } catch (_: StaleObjectException) {
                null
            }
        }, TIMEOUT)
        return checkNotNull(bounds) { "Placed Hibi widget does not display the expected greeting: ${locale.greeting}" }
    }

    fun tapAndVerifyActivity(widget: Rect) {
        assertTrue(device.click(widget.centerX(), widget.centerY()))
        find(By.pkg(app).depth(0).hasDescendant(By.pkg(app).text(locale.signIn)),
            "localized sign-in button in the foreground Hibi activity")
        assertEquals(app, device.currentPackageName)
    }

    private fun find(selector: BySelector, description: String): UiObject2 =
        checkNotNull(device.wait(Until.findObject(selector), TIMEOUT)) { "Not found: $description ($selector)" }

    companion object {
        const val LAUNCHER = "com.google.android.apps.nexuslauncher"
        private const val TIMEOUT = 10_000L
    }
}

internal fun captureVerificationImage(name: String, bounds: Rect? = null) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val screenshot = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
    // Fit the signed-out panel while still excluding the status and navigation bars.
    val margin = screenshot.width / 16
    val crop = bounds ?: Rect(margin, screenshot.height / 3,
        screenshot.width - margin, screenshot.height * 2 / 3)
    val image = Bitmap.createBitmap(screenshot, crop.left, crop.top, crop.width(), crop.height())
    val directory = File(instrumentation.targetContext.filesDir, "verification").apply { mkdirs() }
    File(directory, "$name.png").outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
}
