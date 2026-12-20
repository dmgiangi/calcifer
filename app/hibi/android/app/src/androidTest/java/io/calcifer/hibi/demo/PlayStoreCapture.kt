package io.calcifer.hibi.demo

import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.view.WindowInsets
import android.view.WindowMetrics
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.TimeoutException

internal fun capturePlayStoreImage(name: String, metrics: WindowMetrics) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val automation = instrumentation.uiAutomation
    automation.serviceInfo = automation.serviceInfo.apply {
        flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
    }
    val bounds = metrics.bounds
    val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
        WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
    )
    val crop = Rect(bounds.left + insets.left, bounds.top + insets.top,
        bounds.right - insets.right, bounds.bottom - insets.bottom)

    fun checkForeground() {
        val windows = automation.windows
        val app = instrumentation.targetContext.packageName
        val focused = windows.singleOrNull { it.isFocused && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        check(focused != null && focused.root?.packageName == app && windows.none { window ->
            val frame = Rect().also(window::getBoundsInScreen)
            window.layer > focused.layer && Rect.intersects(frame, crop) && window.root?.packageName != app
        }) { "A system window covers Hibi; dismiss overlays before capturing" }
    }

    try {
        automation.waitForIdle(500, 3_000)
    } catch (_: TimeoutException) {
        checkForeground()
        error("Hibi's capture window did not settle; close any system overlays and retry")
    }
    checkForeground()
    val screenshot = checkNotNull(automation.takeScreenshot()) { "Android did not return a screenshot" }
    checkForeground()
    check(bounds == Rect(0, 0, 1080, 1920) && screenshot.width == bounds.width() && screenshot.height == bounds.height()) {
        "Expected fullscreen portrait Hibi at 1080x1920"
    }
    check(!crop.isEmpty && bounds.contains(crop)) { "Invalid Hibi screenshot insets" }
    val image = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888)
    val left = (image.width - crop.width()) / 2
    val top = (image.height - crop.height()) / 2
    Canvas(image).apply {
        drawColor(screenshot.getPixel(crop.left, crop.top))
        drawBitmap(screenshot, crop, Rect(left, top, left + crop.width(), top + crop.height()), null)
    }
    screenshot.recycle()
    val directory = File(instrumentation.targetContext.filesDir, "verification").apply { mkdirs() }
    File(directory, "$name.png").outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    image.recycle()
}
