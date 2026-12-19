package io.calcifer.hibi.build

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

internal const val HIBI_APP = "io.calcifer.hibi.fixture"
internal const val HIBI_TEST_APP = "$HIBI_APP.test"
internal const val CHROME = "com.android.chrome"
internal const val FIXTURE_PORT = 18443
internal const val FIXTURE_ORIGIN = "https://localhost:$FIXTURE_PORT"
private const val CA_DIR = "/data/misc/user/0/cacerts-added"
private const val CHROME_COMMAND_LINE = "/data/local/tmp/chrome-command-line"
private const val CHROME_FIXTURE_FLAGS = "hibi-fixture --enable-automation"
private const val REVERSE_PORT = "tcp:$FIXTURE_PORT"
internal val PRIVATE_FILE = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
internal val PRIVATE_DIR = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))

// Only fixed labels and explicitly approved observations may appear in these errors.
internal class IntegrationFailure(message: String) : RuntimeException(message)

internal fun requireIntegration(condition: Boolean, reason: String) {
    if (!condition) throw IntegrationFailure(reason)
}

internal inline fun <T> safeStep(label: String, action: () -> T): T = try {
    action()
} catch (error: IntegrationFailure) {
    throw error
} catch (_: InterruptedException) {
    Thread.currentThread().interrupt()
    throw IntegrationFailure("$label interrupted")
} catch (error: Exception) {
    throw IntegrationFailure("$label failed").apply {
        error.suppressed.filterIsInstance<IntegrationFailure>().forEach(::addSuppressed)
    }
}

internal class OwnedResources : AutoCloseable {
    private val finalizers = ArrayDeque<Pair<String, () -> Unit>>()
    private var closed = false

    fun own(label: String, release: () -> Unit) {
        check(!closed)
        finalizers.addFirst(label to release)
    }

    override fun close() {
        if (closed) return
        closed = true
        val failed = mutableListOf<String>()
        var interrupted = Thread.interrupted()
        while (finalizers.isNotEmpty()) {
            val (label, release) = finalizers.removeFirst()
            try {
                release()
            } catch (_: Exception) {
                failed += label
            } finally {
                interrupted = Thread.interrupted() || interrupted
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
        requireIntegration(failed.isEmpty(), "Cleanup failed: ${failed.joinToString()}")
    }
}

// This lock also serializes independent Gradle invocations by this host user. Keep the inode
// after close: deleting a locked file allows a second process to lock a different inode.
internal fun takeHostLock(): AutoCloseable = safeStep("Integration host lock") {
    val uid = Files.getAttribute(Path.of("/proc/self"), "unix:uid") as Int
    val path = Path.of("/tmp", "hibi-android-integration-$uid.lock")
    val channel = FileChannel.open(path, setOf(CREATE, WRITE, NOFOLLOW_LINKS), PRIVATE_FILE)
    try {
        requireIntegration(channel.tryLock() != null, "Another Hibi integration run owns the host lock")
        channel
    } catch (error: Exception) {
        channel.close()
        throw error
    }
}

internal data class Command(
    val label: String,
    val args: List<String>,
    val timeoutMs: Long = 15_000,
    val input: ByteArray? = null,
    val directory: Path? = null,
    val environment: Map<String, String> = hostEnvironment(),
) {
    // Arguments and environment are not a diagnostic surface.
    override fun toString() = label
}

internal fun hostEnvironment(): Map<String, String> = listOf(
    "PATH", "HOME", "CARGO_HOME", "RUSTUP_HOME", "RUSTUP_TOOLCHAIN", "USER", "LOGNAME",
).mapNotNull { name -> System.getenv(name)?.let { name to it } }.toMap() + ("LC_ALL" to "C")

internal interface HostCommands {
    fun run(command: Command)
    fun <T> read(command: Command, limit: Int = 256 * 1024, decode: (ByteArray) -> T): T
    fun start(command: Command): Process
}

internal class LocalCommands : HostCommands {
    private fun launch(command: Command, capture: Boolean): Process = safeStep(command.label) {
        ProcessBuilder(command.args)
            .directory(command.directory?.toFile())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .redirectOutput(if (capture) ProcessBuilder.Redirect.PIPE else ProcessBuilder.Redirect.DISCARD)
            .apply { environment().apply { clear(); putAll(command.environment) } }
            .start()
    }

    override fun start(command: Command): Process = launch(command, false).also { process ->
        try {
            process.outputStream.close()
        } catch (_: IOException) {
            stop(process)
            throw IntegrationFailure("${command.label}: could not close stdin")
        }
    }

    override fun run(command: Command) = execute(command, 0) { Unit }

    override fun <T> read(command: Command, limit: Int, decode: (ByteArray) -> T): T =
        execute(command, limit, decode)

    private fun <T> execute(command: Command, limit: Int, decode: (ByteArray) -> T): T = safeStep(command.label) {
        val process = launch(command, limit > 0)
        val reader = if (limit > 0) FutureTask {
            process.inputStream.use { it.readNBytes(limit + 1) }
        }.also { Thread(it, "hibi-command-output").apply { isDaemon = true; start() } } else null
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(command.timeoutMs)
        fun remaining() = (deadline - System.nanoTime()).coerceAtLeast(0)
        try {
            // Inputs are small (password lines only) and fit into the subprocess stdin pipe.
            process.outputStream.use { if (command.input != null) it.write(command.input) }
            requireIntegration(process.waitFor(remaining(), TimeUnit.NANOSECONDS), "${command.label} timed out")
            val exit = process.exitValue()
            requireIntegration(exit == 0, "${command.label} failed (exit $exit)")
            val bytes = reader?.get(remaining(), TimeUnit.NANOSECONDS) ?: ByteArray(0)
            requireIntegration(bytes.size <= limit, "${command.label} exceeded the output limit")
            decode(bytes)
        } finally {
            if (process.isAlive) stop(process)
            reader?.cancel(true)
        }
    }

    companion object {
        fun stop(process: Process) {
            // A timed out Cargo/ADB command may have started children that hold its pipes open.
            val children = process.descendants().use { it.toList() }
            children.asReversed().forEach { it.destroy() }
            process.destroy()
            var interrupted = Thread.interrupted()
            try {
                try {
                    process.waitFor(2, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
                children.asReversed().filter { it.isAlive }.forEach { it.destroyForcibly() }
                if (process.isAlive) process.destroyForcibly()
                try {
                    requireIntegration(process.waitFor(2, TimeUnit.SECONDS), "Process teardown timed out")
                } catch (_: InterruptedException) {
                    interrupted = true
                    requireIntegration(!process.isAlive, "Process teardown interrupted")
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt()
            }
        }
    }
}

internal data class IntegrationProfile(val serial: String, val avd: String, val api: Int, val build: String, val revision: String) {
    companion object {
        private val supported = listOf(
            IntegrationProfile("", "hibi-api36", 36, "BE2A.250530.026.F3", "13894323"),
            IntegrationProfile("", "hibi-api37", 37, "CE2A.260420.051.A3", "16571990"),
        ).associateBy { it.avd }

        private fun isEmulatorSerial(serial: String): Boolean =
            serial.matches(Regex("emulator-[1-9][0-9]{3,4}")) && serial.substringAfter('-').toInt() in 1..65535

        fun validateSelection(serials: List<String>, expectedProfiles: Map<String, String>) {
            requireIntegration(serials.isNotEmpty(), "Select a dedicated integration emulator by explicit ADB serial")
            requireIntegration(serials.all(::isEmulatorSerial), "Integration targets must be explicit emulator serials")
            requireIntegration(serials.distinct().size == serials.size, "Select each integration emulator only once")
            requireIntegration(expectedProfiles.keys.all { it in serials } && expectedProfiles.values.all { it in supported },
                "Expected profiles must map selected serials to hibi-api36 or hibi-api37")
        }

        fun discover(host: HostCommands, adb: Path, serial: String, expected: String? = null): IntegrationProfile {
            requireIntegration(isEmulatorSerial(serial), "Integration targets must be explicit emulator serials")
            fun query(vararg args: String) = Command("$serial: inspect AVD identity", listOf(adb.toString(), "-s", serial, *args))
            requireIntegration(host.read(query("get-state")) { it.decodeToString().trim() == "device" },
                "$serial is not an online emulator")
            return host.read(query("emu", "avd", "name")) { output ->
                val profile = supported[output.decodeToString().trim().lineSequence().first()]
                    ?: throw IntegrationFailure("$serial must be a dedicated hibi-api36 or hibi-api37 AVD")
                requireIntegration(expected == null || profile.avd == expected, "$serial does not match its expected AVD profile")
                profile.copy(serial = serial)
            }
        }
    }
}

internal class IntegrationDevice(private val host: HostCommands, private val adb: Path, val profile: IntegrationProfile) {
    private val serial get() = profile.serial

    fun command(label: String, vararg args: String, timeoutMs: Long = 15_000, input: ByteArray? = null) =
        Command("$serial: $label", listOf(adb.toString(), "-s", serial, *args), timeoutMs, input)

    private fun run(label: String, vararg args: String, timeoutMs: Long = 15_000, input: ByteArray? = null) =
        host.run(command(label, *args, timeoutMs = timeoutMs, input = input))

    private fun matches(label: String, vararg args: String, test: (String) -> Boolean) =
        host.read(command(label, *args)) { test(it.decodeToString().trim()) }

    fun preflight(browser: Boolean = true) {
        requireIntegration(matches("ADB state", "get-state") { it == "device" }, "$serial is not an online emulator")
        requireIntegration(matches("AVD name", "emu", "avd", "name") { it.lineSequence().first() == profile.avd },
            "$serial must be the dedicated ${profile.avd} AVD")
        val expected = listOf(
            Triple("boot", listOf("getprop", "sys.boot_completed"), "1"),
            Triple("SDK", listOf("getprop", "ro.build.version.sdk"), profile.api.toString()),
            Triple("build ID", listOf("getprop", "ro.build.id"), profile.build),
            Triple("image revision", listOf("getprop", "ro.build.version.incremental"), profile.revision),
            Triple("build type", listOf("getprop", "ro.build.type"), "userdebug"),
            Triple("airplane mode", listOf("settings", "get", "global", "airplane_mode_on"), "1"),
            Triple("Wi-Fi", listOf("settings", "get", "global", "wifi_on"), "0"),
        )
        for ((label, args, value) in expected) {
            requireIntegration(matches(label, "shell", *args.toTypedArray()) { it == value }, "$serial: unexpected $label")
        }
        requireIntegration(matches("reverse list", "reverse", "--list") { output ->
            output.lineSequence().none { it.trim().split(Regex("\\s+")).takeLast(2).firstOrNull() == REVERSE_PORT }
        }, "$serial already has the fixture reverse port")
        requireIntegration(matches("fixture packages", "shell", "pm", "list", "packages", HIBI_APP) { output ->
            output.lineSequence().none { it in setOf("package:$HIBI_APP", "package:$HIBI_TEST_APP") }
        }, "$serial already has fixture packages; check teardown before rerunning")
        if (browser) {
            requireIntegration(matches("Chrome package", "shell", "pm", "list", "packages", CHROME) { output ->
                output.lineSequence().any { it == "package:$CHROME" }
            }, "$serial has no Chrome package")
            requireIntegration(matches("Chrome command line", "shell",
                "if [ -e $CHROME_COMMAND_LINE ] || [ -L $CHROME_COMMAND_LINE ]; then echo present; else echo absent; fi",
            ) { it == "absent" }, "$serial already has a Chrome command line; check ownership before rerunning")
        }
        // Only browser fixtures install a system user CA; Google tests use process-local TLS.
        if (browser && isRoot()) requireEmptyTrustStore()
    }

    private fun isRoot() = matches("ADB user", "shell", "id", "-u") { output ->
        requireIntegration(output.matches(Regex("[0-9]+")), "$serial: unexpected ADB user")
        output == "0"
    }

    private fun requireEmptyTrustStore() = run("Existing user CA directory check", "shell", "test ! -e $CA_DIR && test ! -L $CA_DIR")

    fun prepare(owned: OwnedResources, ca: Path, caName: String, apk: Path, testApk: Path, browser: Boolean = true) {
        requireIntegration(caName.matches(Regex("[a-f0-9]{8}\\.0")), "Unexpected fixture CA filename")
        preflight(browser)
        if (browser) prepareBrowserTrust(owned, ca, caName)
        owned.own("remove fixture reverse") {
            val ownedMapping = matches("check owned fixture reverse", "reverse", "--list") { output ->
                output.lineSequence().any { it.trim().split(Regex("\\s+")).takeLast(2) == listOf(REVERSE_PORT, REVERSE_PORT) }
            }
            if (ownedMapping) run("remove fixture reverse", "reverse", "--remove", REVERSE_PORT)
        }
        run("install fixture reverse", "reverse", "--no-rebind", REVERSE_PORT, REVERSE_PORT)
        if (browser) prepareChrome(owned)
        for ((pkg, file) in listOf(HIBI_APP to apk, HIBI_TEST_APP to testApk)) {
            owned.own("uninstall $pkg") {
                if (matches("check owned fixture package", "shell", "pm", "list", "packages", pkg) { output ->
                    output.lineSequence().any { it == "package:$pkg" }
                }) run("uninstall fixture package", "uninstall", pkg, timeoutMs = 30_000)
            }
            run("install fixture package", "install", "--pkg", pkg, file.toString(), timeoutMs = 90_000)
        }
        if (!browser) {
            run("stage test-only public CA", "shell", "-T",
                "run-as $HIBI_APP sh -c 'umask 077; mkdir -p files && cat >files/hibi-google-fixture-ca.pem'",
                input = Files.readAllBytes(ca))
        }
    }

    private fun prepareBrowserTrust(owned: OwnedResources, ca: Path, caName: String) {
        if (!isRoot()) {
            owned.own("restore non-root ADB") {
                run("restore non-root ADB", "unroot")
                run("wait for ADB", "wait-for-device")
            }
            run("enable root ADB", "root")
            run("wait for rooted ADB", "wait-for-device")
            requireIntegration(isRoot(), "$serial must support ADB root")
        }
        requireEmptyTrustStore()
        // The directory was confirmed absent under the host lock. Register cleanup before
        // mkdir so an ADB timeout after a successful remote command does not strand it.
        owned.own("remove fixture CA") {
            run("remove fixture CA", "shell", "if [ -d $CA_DIR ] && [ ! -L $CA_DIR ]; then rm -f $CA_DIR/$caName && rmdir $CA_DIR; fi")
        }
        run("create fixture CA directory", "shell", "mkdir", CA_DIR)
        run("stop Chrome for trust update", "shell", "am", "force-stop", CHROME)
        run("push fixture CA", "push", ca.toString(), "$CA_DIR/$caName")
        run("apply fixture CA permissions", "shell", "chown system:system $CA_DIR $CA_DIR/$caName && " +
            "chmod 755 $CA_DIR && chmod 644 $CA_DIR/$caName && restorecon -R $CA_DIR")
    }

    private fun prepareChrome(owned: OwnedResources) {
        // Suppress the password-save UI without changing login, consent, redirects, or TLS.
        val flagsFile = "$CHROME_COMMAND_LINE.hibi-${UUID.randomUUID()}"
        owned.own("remove fixture Chrome command line") {
            run("remove fixture Chrome command line", "shell",
                "if [ ! -L $CHROME_COMMAND_LINE ] && [ $CHROME_COMMAND_LINE -ef $flagsFile ]; " +
                    "then rm $CHROME_COMMAND_LINE || exit 1; fi; rm -f $flagsFile")
        }
        // Keep the unique file so teardown can prove ownership by matching file identity.
        run("install fixture Chrome command line", "shell",
            "set -C; umask 022; printf '%s\\n' '$CHROME_FIXTURE_FLAGS' > $flagsFile && " +
                "ln -T $flagsFile $CHROME_COMMAND_LINE")
        owned.own("clear Chrome fixture state") { clear(CHROME) }
    }

    private fun clear(pkg: String) = requireIntegration(
        matches("clear fixture app data", "shell", "pm", "clear", pkg) { it == "Success" },
        "$serial: could not clear fixture app data",
    )

    fun pinFixtureEnglish() = run("pin fixture app language", "shell", "cmd", "locale", "set-app-locales", HIBI_APP,
        "--user", "current", "--locales", "en")

    fun stageLogins(inputs: List<Pair<String, String>>) {
        clear(CHROME)
        clear(HIBI_APP)
        // pm clear can reset the app language. Never modify the device or Chrome locale.
        pinFixtureEnglish()
        val data = inputs.joinToString("") { (name, password) -> "$name\n$password\n" }.encodeToByteArray()
        try {
            run("stage fixture logins", "shell", "-T",
                "run-as $HIBI_APP sh -c 'umask 077; mkdir -p files && cat >files/hibi-login'", input = data)
        } finally {
            data.fill(0)
        }
    }

    fun stopApp() = run("stop Hibi process", "shell", "am", "force-stop", HIBI_APP)
}

internal fun awaitReady(
    label: String,
    timeoutMs: Long,
    processAlive: () -> Boolean = { true },
    nanoTime: () -> Long = System::nanoTime,
    pause: (Long) -> Unit = Thread::sleep,
    ready: (remainingMs: Long) -> Boolean,
) {
    val deadline = nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (true) {
        requireIntegration(processAlive(), "$label exited at startup")
        val remaining = deadline - nanoTime()
        requireIntegration(remaining > 0, "$label did not become ready")
        if (ready(TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1)) && nanoTime() < deadline) return
        val sleep = (deadline - nanoTime()).coerceAtLeast(0)
        pause(TimeUnit.NANOSECONDS.toMillis(sleep).coerceAtMost(150))
    }
}
