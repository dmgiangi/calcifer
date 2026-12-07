package io.calcifer.hibi.demo

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HibiBrowserTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)
    private val app = context.packageName
    private val utc = Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z")
    private var stage = "reading fixture input"

    @Test fun member() = flow(true)
    @Test fun nonMember() = flow(false)

    private fun flow(allowed: Boolean) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("hibiIsolatedFixture") == "true")
        check(app == "io.calcifer.hibi.demo.fixture")
        try {
            val input = File(context.filesDir, "hibi-login")
            val fields = try { input.readLines() } finally { input.delete() }
            check(fields.size == 2)
            stage = "opening Hibi"
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            appText("Sign in").click()
            stage = "waiting for issuer login in Chrome"
            val edits = loginFields()
            stage = "entering fixture credentials in Chrome"
            edits[0].text = fields[0]
            edits[1].text = fields[1]
            // Hide the soft keyboard so the submit button is not obscured.
            if (device.hasObject(By.pkg("com.google.android.inputmethod.latin"))) device.pressBack()
            stage = "submitting issuer login in Chrome"
            checkNotNull(device.wait(Until.findObject(By.pkg(CHROME).text("Sign in").clazz("android.widget.Button")), 8_000)).click()
            stage = "waiting for Hibi callback"
            val terminal = if (allowed) "Signed in" else "Access denied"
            val result = checkNotNull(device.wait(Until.findObject(By.pkg(app).text(Pattern.compile(
                "Signed in|Access denied|Sign-in failed|Sign-in canceled|Invalid sign-in response",
            ))), 20_000)).text
            stage = when (result) {
                "Sign-in failed" -> "exchanging or validating the returned tokens"
                "Sign-in canceled" -> "returning from the browser without a callback"
                "Invalid sign-in response" -> "validating callback state"
                else -> "checking authorization outcome"
            }
            check(result == terminal && device.currentPackageName == app)
            val status = Bundle()
            if (allowed) {
                stage = "reading protected time"
                appText("Get server time").click()
                val value = checkNotNull(device.wait(Until.findObject(By.pkg(app).text(utc)), 15_000)).text
                check(utc.matcher(value).matches())
                status.putString("hibiObservedUtc", value)
            } else {
                check(!device.hasObject(By.pkg(app).text("Signed in")))
                check(!device.hasObject(By.pkg(app).text("Get server time")))
                check(!device.hasObject(By.pkg(app).text(utc)))
            }
            stage = "capturing only the Hibi result screen"
            check(device.currentPackageName == app)
            captureHibiWindow()
            status.putString("hibiResult", if (allowed) "authorized" else "denied")
            instrumentation.sendStatus(Activity.RESULT_OK, status)
        } catch (_: Exception) {
            // Never include UI dumps, response bodies, exceptions or credential input in output.
            fail("Hibi browser flow failed at: $stage")
        }
    }

    private fun captureHibiWindow() {
        // Copy Hibi's activity surface, not the display (browser, keyboard and notifications).
        val copied = CountDownLatch(1)
        lateinit var image: Bitmap
        var success = false
        instrumentation.waitForIdleSync()
        instrumentation.runOnMainSync {
            val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<MainActivity>().single()
            val decor = activity.window.decorView
            image = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
            PixelCopy.request(activity.window, image, { result ->
                success = result == PixelCopy.SUCCESS
                copied.countDown()
            }, Handler(Looper.getMainLooper()))
        }
        check(copied.await(5, TimeUnit.SECONDS) && success)
        File(context.cacheDir, "hibi-result.png").outputStream().use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    private fun appText(value: String, timeout: Long = 10_000): UiObject2 =
        checkNotNull(device.wait(Until.findObject(By.pkg(app).text(value)), timeout))

    private fun loginFields(): List<UiObject2> {
        val end = SystemClock.elapsedRealtime() + 40_000
        val consent = listOf("Use without an account", "Continue without an account", "No thanks",
            "Accept & continue", "Got it", "Continue")
        while (SystemClock.elapsedRealtime() < end) {
            val fields = device.findObjects(By.pkg(CHROME).clazz("android.widget.EditText"))
                .filter { it.resourceName != "$CHROME:id/url_bar" }
            if (fields.size == 2) return fields
            consent.firstNotNullOfOrNull { device.findObject(By.pkg(CHROME).text(it)) }?.click()
            SystemClock.sleep(350)
        }
        error("issuer login form unavailable")
    }

    private companion object { const val CHROME = "com.android.chrome" }
}
