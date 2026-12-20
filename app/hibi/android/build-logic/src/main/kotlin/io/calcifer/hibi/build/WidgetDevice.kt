package io.calcifer.hibi.build

import java.io.File
import java.io.IOException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
import javax.security.auth.x500.X500Principal

internal const val WIDGET_APP = HIBI_APP
internal const val WIDGET_TEST_APP = "$WIDGET_APP.test"
internal const val WIDGET_RUNNER = "androidx.test.runner.AndroidJUnitRunner"
private const val WIDGET_LAUNCHER = "com.google.android.apps.nexuslauncher"
private const val TEST_NAMESPACE = "io.calcifer.hibi.demo"
private const val OUTPUT_LIMIT = 8 * 1024 * 1024

internal data class WidgetCommandResult(val exitCode: Int, val output: ByteArray) {
    val text: String get() = output.toString(Charsets.UTF_8).trim()

    fun requireSuccess(step: String): WidgetCommandResult = apply {
        check(exitCode == 0) { "$step failed (exit $exitCode)" }
    }
}

// Keep raw output in memory, not the console or reports. Save only allowlisted evidence.
private fun widgetCommand(executable: File, step: String, vararg args: String, timeoutSeconds: Long = 30): WidgetCommandResult {
    val command = ProcessBuilder(listOf(executable.absolutePath, *args))
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .apply {
            environment().apply {
                clear()
                putAll(hostEnvironment())
                System.getenv("JAVA_HOME")?.let { put("JAVA_HOME", it) }
            }
        }
    val process = try {
        command.start()
    } catch (_: IOException) {
        error("Could not start ${executable.name} for $step")
    }
    try {
        process.outputStream.close()
        val output = FutureTask { process.inputStream.use { it.readNBytes(OUTPUT_LIMIT + 1) } }
        Thread(output, "hibi-widget-output").apply { isDaemon = true }.start()
        check(process.waitFor(timeoutSeconds, SECONDS)) { "$step timed out (${timeoutSeconds}s)" }
        val bytes = output.get(5, SECONDS)
        check(bytes.size <= OUTPUT_LIMIT) { "$step exceeded the command output limit" }
        return WidgetCommandResult(process.exitValue(), bytes)
    } finally {
        if (process.isAlive) process.destroyForcibly()
    }
}

internal data class WidgetApk(val versionCode: Long, val certificate: String)

internal class WidgetApkTools(private val aapt: File, private val apksigner: File) {
    private fun version(apk: File, expectedPackage: String): String {
        val badging = widgetCommand(aapt, "inspect APK", "dump", "badging", apk.absolutePath)
            .requireSuccess("APK inspection").text.lineSequence().toList()
        val identity = Regex("^package: name='([^']+)' versionCode='([^']*)'.*")
        val (packageName, version) = checkNotNull(badging.mapNotNull(identity::matchEntire).singleOrNull()) {
            "Could not read the APK package and version"
        }.destructured
        check(packageName == expectedPackage && "application-debuggable" in badging) {
            "Expected a debuggable APK with package $expectedPackage"
        }
        return version
    }

    private fun certificate(apk: File): String {
        val signing = widgetCommand(apksigner, "verify APK signature", "verify", "--print-certs", apk.absolutePath)
            .requireSuccess("APK signature verification").text.lineSequence().toList()
        val digest = Regex("Signer #1 certificate SHA-256 digest: ([0-9a-fA-F]{64})")
        val certificate = signing.filter { it.matches(Regex("Signer #[0-9]+ certificate SHA-256 digest: .*")) }
            .singleOrNull()?.let(digest::matchEntire)?.groupValues?.get(1)
        val subject = signing.singleOrNull { it.startsWith("Signer #1 certificate DN: ") }
            ?.removePrefix("Signer #1 certificate DN: ")
        // Order differs across tools; require the standard Android debug subject, not an owner signer.
        val debug = "CN=Android Debug,O=Android,C=US"
        val isDebug = runCatching {
            subject != null && javax.naming.ldap.LdapName(X500Principal(subject).name).rdns.toSet() ==
                javax.naming.ldap.LdapName(debug).rdns.toSet()
        }.getOrDefault(false)
        check(certificate != null && isDebug) { "Expected one verified Android Debug certificate" }
        return certificate.lowercase()
    }

    fun app(apk: File): WidgetApk {
        val code = version(apk, WIDGET_APP).toLongOrNull()
        check(code != null && code > 0) { "Expected a positive integration APK version code" }
        return WidgetApk(code, certificate(apk))
    }

    fun checkTest(apk: File, appCertificate: String) {
        version(apk, WIDGET_TEST_APP)
        check(certificate(apk) == appCertificate) { "Instrumentation APK must have the integration APK's debug signer" }
        val manifest = widgetCommand(aapt, "inspect test runner", "dump", "xmltree", apk.absolutePath, "AndroidManifest.xml")
            .requireSuccess("Test runner inspection").text
        val instrumentation = manifest.lineSequence().map(String::trim)
            .dropWhile { !it.startsWith("E: instrumentation ") }.drop(1)
            .takeWhile { it.startsWith("A: ") }.toList()
        fun hasAttribute(name: String, value: String) = instrumentation.any {
            it.matches(Regex("A: android:$name(?:\\([^)]*\\))?=\"${Regex.escape(value)}\"(?: .*)?"))
        }
        check(hasAttribute("name", WIDGET_RUNNER) && hasAttribute("targetPackage", WIDGET_APP)) {
            "Expected AndroidJUnitRunner targeting the integration APK"
        }
    }
}

internal enum class WidgetAvdProfile(val api: Int, val release: Int, val buildId: String, val incremental: String) {
    API_36(36, 16, "BE2A.250530.026.F3", "13894323"),
    API_37(37, 17, "CE2A.260420.051.A3", "16571990");

    val avdName = "hibi-api$api"

    companion object {
        fun named(name: String): WidgetAvdProfile = checkNotNull(entries.singleOrNull { it.avdName == name }) {
            "Explicitly select the disposable hibi-api36 or hibi-api37 AVD"
        }
    }
}

internal enum class WidgetLocale(val tag: String) {
    ENGLISH("en-US"), ITALIAN("it-IT");

    companion object {
        fun named(tag: String): WidgetLocale = checkNotNull(entries.singleOrNull { it.tag == tag }) {
            "Select en-US or it-IT with --widget-locale"
        }
    }
}

internal class WidgetDevice(
    private val adb: File, val serial: String, val profile: WidgetAvdProfile, val locale: WidgetLocale,
) {
    private var installAttempted = false

    init {
        check(serial.matches(Regex("emulator-[0-9]+"))) { "Select a disposable emulator by its explicit emulator-NNNN serial" }
    }

    private fun run(step: String, vararg args: String, timeout: Long = 30) =
        widgetCommand(adb, step, "-s", serial, *args, timeoutSeconds = timeout)

    private fun read(step: String, vararg args: String) = run(step, *args).requireSuccess(step).text

    private fun shell(vararg args: String) = read("adb shell ${args.first()}", "shell", *args)
    private fun prop(name: String) = shell("getprop", name)

    private fun checkAvdName() {
        check(read("check AVD name", "emu", "avd", "name").lineSequence().firstOrNull()?.trim() == profile.avdName) {
            "Refusing to modify $serial: expected the dedicated ${profile.avdName} AVD"
        }
    }

    fun preflight() {
        check(read("check emulator connection", "get-state") == "device") { "Target emulator must be connected" }
        checkAvdName()
        check(prop("ro.kernel.qemu") == "1" && prop("sys.boot_completed") == "1") { "Wait for the AVD to boot" }
        check(prop("ro.build.version.sdk") == "${profile.api}" && prop("ro.build.id") == profile.buildId &&
            prop("ro.build.version.incremental") == profile.incremental) { "Wrong pinned Android system image for ${profile.avdName}" }
        check(prop("persist.sys.locale").ifEmpty { prop("ro.product.locale") } == locale.tag) {
            "Expected the AVD system locale ${locale.tag}; set it in Android Settings before running the check"
        }
        check(shell("wm", "size").lineSequence().last().trim().endsWith(": 1080x1920") &&
            shell("wm", "density").lineSequence().last().trim().endsWith(": 420")) { "Expected 1080x1920 at 420 dpi" }
        check(shell("settings", "get", "system", "font_scale") == "1.0") { "Expected AVD font scale 1.0" }
        val users = Regex("UserInfo\\{([0-9]+):").findAll(shell("pm", "list", "users")).map { it.groupValues[1] }.toList()
        check(users == listOf("0") && shell("am", "get-current-user") == "0") { "Expected only the disposable AVD owner profile" }
        val home = shell("cmd", "package", "resolve-activity", "--brief", "-a", "android.intent.action.MAIN",
            "-c", "android.intent.category.HOME")
        check(home.lineSequence().last().startsWith("$WIDGET_LAUNCHER/") && version(WIDGET_LAUNCHER) == 907L) {
            "Expected Pixel Launcher version code 907 as Home"
        }
        check(read("check ADB reverse mappings", "reverse", "--list").isEmpty()) {
            "Remove ADB reverse mappings on the disposable AVD before running offline widget checks"
        }
        val enabledPackages = shell("pm", "list", "packages", "-e", "--user", "0", TEST_NAMESPACE).lineSequence().toSet()
        check("package:$TEST_NAMESPACE" !in enabledPackages && "package:$TEST_NAMESPACE.phone" !in enabledPackages) {
            "Use a disposable AVD without an enabled prototype or owner Hibi APK: those APKs share the widget picker label"
        }
    }

    fun preflightPlayCapture() {
        preflight()
        check(shell("dumpsys", "SurfaceFlinger").lineSequence().any { it.startsWith("GLES:") && "SwiftShader" in it }) {
            "Boot the disposable AVD with -gpu swiftshader"
        }
        check(shell("cmd", "overlay", "lookup", "android", "android:integer/config_navBarInteractionMode") == "2") {
            "Use gesture navigation on the disposable AVD for Play capture"
        }
        val packages = shell("pm", "list", "packages", "--user", "0", WIDGET_APP).lineSequence().toSet()
        check("package:$WIDGET_APP" !in packages && "package:$WIDGET_TEST_APP" !in packages) {
            "Use a clean disposable AVD without the Hibi integration and instrumentation APKs installed"
        }
    }

    fun prepareOffline() {
        shell("cmd", "connectivity", "airplane-mode", "enable")
        shell("svc", "wifi", "disable")
        shell("svc", "data", "disable")
        shell("cmd", "uimode", "night", "no")
        shell("wm", "user-rotation", "lock", "0")
        for (scale in listOf("window_animation_scale", "transition_animation_scale", "animator_duration_scale")) {
            shell("settings", "put", "global", scale, "0")
        }
        checkOffline()
    }

    fun checkOffline() {
        val states = mapOf("airplane_mode_on" to "1", "wifi_on" to "0", "mobile_data" to "0")
        check(states.all { (key, value) -> shell("settings", "get", "global", key) == value }) {
            "Expected airplane mode on and Wi-Fi and mobile data off"
        }
    }

    private fun version(pkg: String): Long? = Regex("(?m)^\\s*versionCode=(\\d+)\\b")
        .find(shell("dumpsys", "package", pkg))?.groupValues?.get(1)?.toLongOrNull()

    private fun uninstallIfPresent(pkg: String) {
        if (shell("pm", "list", "packages", "--user", "0", pkg).lineSequence().any { it.trim() == "package:$pkg" }) {
            check(read("uninstall $pkg", "uninstall", pkg).lineSequence().last().trim() == "Success") { "Could not remove $pkg" }
        }
    }

    fun withInstalledWidgetApps(action: () -> Unit) {
        var failure: Throwable? = null
        try {
            action()
        } catch (cause: Throwable) {
            failure = cause
            throw cause
        } finally {
            if (installAttempted) {
                val cleanup = runCatching {
                    checkAvdName()
                    uninstallIfPresent(WIDGET_TEST_APP)
                    uninstallIfPresent(WIDGET_APP)
                }.exceptionOrNull()
                if (cleanup != null) failure?.addSuppressed(cleanup) ?: throw cleanup
            }
        }
    }

    fun installFresh(apk: File, metadata: WidgetApk, testApk: File, resetLauncher: Boolean = true) {
        if (resetLauncher) {
            uninstallIfPresent(WIDGET_TEST_APP)
            uninstallIfPresent(WIDGET_APP)
            check(shell("pm", "clear", "--user", "0", WIDGET_LAUNCHER) == "Success") {
                "Could not reset the launcher on the disposable AVD"
            }
            shell("input", "keyevent", "KEYCODE_HOME")
        }
        installAttempted = true
        install(apk)
        install(testApk)
        check(version(WIDGET_APP) == metadata.versionCode) { "Installed Hibi version does not match the verified APK" }
    }

    private fun install(apk: File, vararg options: String) {
        val result = run("install APK", "install", "--user", "0", *options, apk.absolutePath, timeout = 90)
        check(result.exitCode == 0 && result.text.lineSequence().last() == "Success") { "Could not install verified widget-check APK" }
    }

    fun replace(apk: File, older: WidgetApk, current: WidgetApk) {
        check(version(WIDGET_APP) == older.versionCode) { "Installed Hibi no longer matches the older integration APK" }
        install(apk, "-r")
        check(version(WIDGET_APP) == current.versionCode) { "Package update did not install the higher version code" }
    }

    fun instrument(test: WidgetTest, vararg args: String): WidgetCommandResult = run("instrument ${test.simpleClass}",
        "shell", "am", "instrument", "--user", "0", "-w", "-r", "-e", "hibiWidgetLocale", locale.tag,
        *args, "-e", "class", "$TEST_NAMESPACE.${test.simpleClass}#${test.method}",
        "$WIDGET_TEST_APP/$WIDGET_RUNNER", timeout = 120)

    fun screenshot(surface: String): ByteArray = run("read $surface crop", "exec-out", "run-as", WIDGET_APP,
        "cat", "files/verification/$surface.png").requireSuccess("Read $surface crop").output

    fun widgetViews(): Map<Int, String?> = widgetViews(shell("dumpsys", "appwidget"))
}

/** Only examine instance entries, not provider registration or a different package's widget. */
internal fun widgetViews(dump: String): Map<Int, String?> {
    val idPattern = Regex("\\[\\d+] id=(\\d+).*?")
    val providerPattern = Regex("(?:^|[={\\s])${Regex.escape("$WIDGET_APP/$TEST_NAMESPACE.HelloWidgetReceiver")}(?:[}\\s,]|$)")
    val viewsPattern = Regex("^views=android\\.widget\\.RemoteViews@([0-9a-fA-F]+).*")
    val widgets = linkedMapOf<Int, String?>()
    var id: Int? = null
    var matches = false
    var views: String? = null
    fun finish() {
        id?.takeIf { matches }?.let { widgets[it] = views }
        matches = false
        views = null
    }
    dump.lineSequence().dropWhile { it.trim() != "Widgets:" }.drop(1)
        .takeWhile { it.isBlank() || it.first().isWhitespace() || it.startsWith("[") }.forEach { line ->
            val field = line.trim()
            val nextId = idPattern.matchEntire(field)?.groupValues?.get(1)?.toIntOrNull()
            if (nextId != null) {
                finish()
                id = nextId
            } else if (field.startsWith("provider=")) {
                matches = providerPattern.containsMatchIn(field)
            } else if (field.startsWith("views=")) {
                views = viewsPattern.matchEntire(field)?.groupValues?.get(1)
            }
        }
    finish()
    return widgets
}

internal data class WidgetTest(val simpleClass: String, val method: String) {
    fun accepts(result: WidgetCommandResult): Boolean {
        val lines = result.text.lineSequence().map(String::trim).toList()
        val cases = mutableListOf<Triple<String?, String?, String>>()
        var name: String? = null
        var test: String? = null
        for (line in lines) {
            when {
                line.startsWith("INSTRUMENTATION_STATUS: class=") -> name = line.substringAfter('=')
                line.startsWith("INSTRUMENTATION_STATUS: test=") -> test = line.substringAfter('=')
                line.startsWith("INSTRUMENTATION_STATUS_CODE: ") -> {
                    cases += Triple(name, test, line.substringAfter(": "))
                    name = null
                    test = null
                }
            }
        }
        return result.exitCode == 0 && lines.count { it == "OK (1 test)" } == 1 &&
            lines.filter { it.startsWith("INSTRUMENTATION_CODE:") } == listOf("INSTRUMENTATION_CODE: -1") &&
            cases == listOf(Triple("$TEST_NAMESPACE.$simpleClass", method, "1"), Triple("$TEST_NAMESPACE.$simpleClass", method, "0"))
    }
}
