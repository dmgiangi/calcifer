package io.calcifer.hibi.build

import java.io.File
import java.util.concurrent.TimeUnit.SECONDS
import javax.imageio.ImageIO

private val appTest = WidgetTest("HelloActivityTest", "showsExpectedHibiWithLauncherLabel")
private val widgetTest = WidgetTest("LauncherWidgetTest", "addsWidgetAndOpensActivity")
private val updatedWidgetTest = WidgetTest("PlacedWidgetTest", "existingWidgetOpensActivity")

private val widgetCheckpoints = listOf(
    "Pixel Launcher workspace", "Widgets menu item", "widget search", "focused widget search field",
    "Hibi widget picker row", "Hibi widget preview", "Add Hibi widget button", "expanded Hibi widget details",
    "workspace after adding Hibi", "localized sign-in button in the foreground Hibi activity",
)
private val widgetAssertions = listOf(
    "Placed Hibi widget does not display the expected greeting",
    "Wrong Android system locale for offline verification",
    "Hibi must follow the system locale for offline verification",
    "Sign-in button is smaller than the 48 dp touch target",
    "Localized text does not fit",
)

internal class WidgetRun(private val device: WidgetDevice, private val report: File, private val log: (String) -> Unit) {
    fun writeProfile() {
        val profile = device.profile
        file("profile.txt").writeText(
            "profile=${profile.avdName}\nserial=${device.serial}\napi=${profile.api}\nrelease=${profile.release}\n" +
                "build-id=${profile.buildId}\nincremental=${profile.incremental}\nlauncher-version-code=907\n" +
                "system-locale=${device.locale.tag}\n",
        )
    }

    private fun file(name: String) = report.resolve(name)

    private fun instrument(test: WidgetTest) {
        val result = device.instrument(test)
        // Retain only known checkpoint labels, not raw instrumentation or accessibility trees.
        check(test.accepts(result)) {
            val output = result.text
            val checkpoint = widgetCheckpoints.firstOrNull { "Not found: $it (" in output }
                ?: widgetAssertions.firstOrNull { it in output }
            "${test.simpleClass}#${test.method} did not report one passing test (ADB exit ${result.exitCode})" +
                (checkpoint?.let { "; checkpoint: $it" } ?: "")
        }
    }

    private fun outcome(name: String, action: () -> String): Boolean {
        val verdict = try {
            "PASS: ${action()}"
        } catch (failure: IllegalStateException) {
            "FAIL: ${failure.message ?: "check failed"}"
        } catch (_: java.io.IOException) {
            "FAIL: Could not read or write evidence for $name"
        }
        val entry = "$name $verdict"
        file("results.txt").appendText("$entry\n")
        log(entry)
        return verdict.startsWith("PASS:")
    }

    fun checkSurfaces(references: File?) {
        device.checkOffline()
        file("offline.txt").writeText("airplane_mode_on=1\nwifi_on=0\nmobile_data=0\n")
        var passed = true
        for ((surface, test) in listOf("app" to appTest, "widget" to widgetTest)) {
            val functional = outcome("$surface functional") {
                instrument(test)
                "${test.simpleClass}#${test.method}"
            }
            if (!functional) {
                passed = false
                continue
            }
            val actual = file("$surface.png")
            val captured = outcome("$surface screenshot") {
                val image = checkNotNull(ImageIO.read(device.screenshot(surface).inputStream())) { "No readable $surface crop" }
                check(ImageIO.write(image, "png", actual)) { "Could not save $surface PNG" }
                "${actual.name} (${image.width}x${image.height})"
            }
            passed = passed && captured
            if (!captured) continue
            if (references == null) {
                val reason = if (device.locale == WidgetLocale.ITALIAN) "no approved Italian reference" else "capture only"
                val entry = "$surface visual NOT RUN: $reason; review ${actual.name}"
                log(entry)
                file("results.txt").appendText("$entry\n")
            } else {
                val visual = outcome("$surface visual") {
                    val reference = references.resolve(actual.name)
                    check(reference.isFile) { "Missing reviewed reference: $reference; run explicit capture to stage candidates" }
                    val diff = file("$surface-diff.png")
                    val comparison = compareWidgetImages(reference, actual, diff)
                    check(comparison.changedPixels == 0L) { "${comparison.changedPixels} changed pixels; see ${diff.name}" }
                    "matches reviewed PNG (${comparison.width}x${comparison.height})"
                }
                passed = passed && visual
            }
        }
        check(passed) { "Offline widget checks failed; see ${file("results.txt")}" }
    }

    fun update(olderApk: File, older: WidgetApk, currentApk: File, current: WidgetApk, testApk: File) {
        device.checkOffline()
        file("offline.txt").writeText("airplane_mode_on=1\nwifi_on=0\nmobile_data=0\n")
        check(outcome("widget update") {
            val update = file("update.txt")
            update.writeText("certificate-sha256=${older.certificate}\nversion-before=${older.versionCode}\n")
            device.installFresh(olderApk, older, testApk)
            instrument(widgetTest)
            val before = device.widgetViews().entries.singleOrNull()
            check(before?.value != null) { "Expected exactly one rendered widget before update" }
            update.appendText("widget-id-before=${before.key}\n")
            device.replace(currentApk, older, current)
            update.appendText("version-after=${current.versionCode}\n")
            // Wait for a fresh RemoteViews instance before instrumentation can restart the app process.
            val deadline = System.nanoTime() + SECONDS.toNanos(30)
            while (true) {
                val after = device.widgetViews()
                check(after.keys == setOf(before.key)) { "Widget ID changed during package replacement" }
                if (after[before.key]?.let { it != before.value } == true) break
                check(System.nanoTime() < deadline) { "Existing widget did not publish new RemoteViews after the update" }
                Thread.sleep(1_000)
            }
            update.appendText("widget-id-after=${before.key}\nredrawn=true\n")
            device.checkOffline()
            instrument(updatedWidgetTest)
            "higher version with the same debug certificate and widget ID; widget redrew and opens signed-out Hibi"
        }) { "In-place widget update failed; see ${file("results.txt")}" }
    }
}
