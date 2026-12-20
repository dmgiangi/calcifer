package io.calcifer.hibi.build

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask
import java.nio.file.Files
import kotlin.io.path.isExecutable
import kotlin.io.path.isRegularFile

private const val GOOGLE_TESTS = "io.calcifer.hibi.demo.HibiGoogleIntegrationTest"
private const val SESSION_TESTS = "io.calcifer.hibi.demo.HibiSessionTest"
private const val RUNNER = "$HIBI_TEST_APP/androidx.test.runner.AndroidJUnitRunner"
private val safeGoogleFailureStages = setOf(
    "checking the isolated target",
    "connecting to the public fixture catalog",
    "validating the fixture HTTPS certificate",
    "opening the reversed fixture connection",
    "waiting for the reversed fixture connection",
    "exchanging a fixture assertion for a Hibi session",
    "initializing the signed-out session",
    "requesting the Hibi nonce",
    "obtaining the disposable identity assertion",
    "submitting the disposable identity assertion",
    "saving the Hibi credential",
    "loading the offline Shopping seed and the published catalog",
    "creating a protected space and adding a catalog item to Shopping",
    "verifying the private Keystore record before restart",
    "silently restoring the persisted session on foreground",
    "checking the restored account and Shopping state",
    "coordinating one renewal across overlapping spaces and Shopping requests",
    "setting up Shopping for an approved creator",
    "denying the unapproved assertion without creating local session state",
    "denying Shopping reads and writes without space membership",
    "reading the same Shopping cart after accepting a real invitation",
    "creating shared data for the deletion fixture",
    "verifying account deletion and all-session revocation",
    "checking the newly admitted account has no inherited state",
)

@UntrackedTask(because = "Uses disposable emulator state and loopback-only services")
public abstract class VerifyHibiGoogleIntegration : DefaultTask() {
    @get:InputFile public abstract val adbExecutable: RegularFileProperty
    @get:InputFile public abstract val integrationApk: RegularFileProperty
    @get:InputFile public abstract val instrumentationApk: RegularFileProperty
    @get:Internal public abstract val repositoryRoot: DirectoryProperty
    @get:OutputDirectory public abstract val reportDirectory: DirectoryProperty
    @get:Input public abstract val serials: ListProperty<String>

    @TaskAction
    public fun verify() {
        try {
            runChecks()
        } catch (error: IntegrationFailure) {
            // Never print raw instrumentation, child process output, or response data.
            throw GradleException(error.message ?: "Google session fixture failed")
        }
    }

    private fun runChecks() {
        val host = LocalCommands()
        val selection = serials.get()
        IntegrationProfile.validateSelection(selection, emptyMap())
        val adb = adbExecutable.get().asFile.toPath().toAbsolutePath()
        val app = integrationApk.get().asFile.toPath().toAbsolutePath()
        val tests = instrumentationApk.get().asFile.toPath().toAbsolutePath()
        requireIntegration(adb.isRegularFile() && adb.isExecutable(), "ADB executable is unavailable")
        requireIntegration(app.isRegularFile() && tests.isRegularFile(), "Both integration APKs must exist")
        takeHostLock().use {
            val profiles = selection.map { IntegrationProfile.discover(host, adb, it) }
            requireIntegration(profiles.map { it.api }.distinct().size == profiles.size, "Select each AVD profile once")
            val devices = profiles.map { IntegrationDevice(host, adb, it) }
            devices.forEach { it.preflight(browser = false) }
            val report = safeStep("Create safe Hibi Google fixture report") {
                Files.createDirectories(reportDirectory.get().asFile.toPath())
                Files.createFile(Files.createTempDirectory(reportDirectory.get().asFile.toPath(), "run.", PRIVATE_DIR)
                    .resolve("results.tsv"), PRIVATE_FILE)
            }
            logger.lifecycle("Google fixture report: ${report.parent.fileName}/${report.fileName}")
            val binaries = prepareGoogleIntegrationHost(host, repositoryRoot.get().asFile.toPath().toAbsolutePath().normalize())
            val failures = mutableListOf<String>()
            for (device in devices) {
                fun record(label: String, passed: Boolean) {
                    val result = if (passed) "pass" else "fail"
                    val line = "${device.profile.avd}\t$label\t$result"
                    Files.writeString(report, "$line\n", java.nio.file.StandardOpenOption.APPEND)
                    logger.lifecycle(line)
                }
                var phase = "fixture setup"
                try {
                    OwnedResources().use { owned ->
                        val fixture = startGoogleFixture(host, binaries, owned)
                        device.prepare(owned, fixture.tls.ca, fixture.tls.caName, app, tests, browser = false)
                        device.pinFixtureEnglish()
                        phase = "shopping contract"
                        verifyShoppingContract(host, device)
                        record(phase, true)

                        fun scenario(method: String, signIns: List<Int>, renewals: List<Int>) {
                            phase = method
                            val signInOffset = fixture.signInStatuses().size
                            val refreshOffset = fixture.refreshStatuses().size
                            val observedFrom = fixture.observations.mark()
                            device.stopApp()
                            try {
                                instrument(host, device, GOOGLE_TESTS, method, google = true)
                            } catch (error: IntegrationFailure) {
                                val observed = fixture.observations.since(observedFrom).filterIsInstance<ApiCall>()
                                    .takeLast(12).joinToString { "${it.route.label}:${it.status}" }
                                throw IntegrationFailure("${error.message} (fixture statuses: ${observed.ifEmpty { "none" }})")
                            }
                            requireIntegration(fixture.signInStatuses().drop(signInOffset) == signIns,
                                "$method: unexpected sign-in traffic")
                            requireIntegration(fixture.refreshStatuses().drop(refreshOffset) == renewals,
                                "$method: unexpected rotation traffic")
                            record(phase, true)
                        }
                        scenario("signInAndPersist", listOf(200), emptyList())
                        scenario("restoreAndRenewConcurrently", emptyList(), listOf(200, 200))
                        scenario("denyWithoutChangingState", listOf(200, 401, 200), emptyList())
                        requireIntegration(fixture.deletionStatuses().isEmpty(), "Deletion was sent before the deletion scenario")
                        scenario("deleteAccountAcrossSessions", listOf(200, 200, 200), listOf(401))
                        requireIntegration(fixture.deletionStatuses() == listOf(204), "Expected one confirmed account deletion")
                        fixture.readmitDeletedIdentity()
                        scenario("registerAfterDeletion", listOf(200), emptyList())

                        for (method in listOf(
                            "canceledOrExpiredAssertionCanBeRetriedWithoutPersistingIt",
                            "keystoreRecordIsEncryptedBoundAndHasNoRecoverableOldTokenAfterMarking",
                            "unresolvedRecordAfterProcessLossIsNeverRedeemedAgain",
                            "preSendFailureKeepsCredentialButRejectionRequiresSignIn",
                            "signOutCannotBeUndoneByLateRotation",
                            "signOutRevokesLateSignInWithoutPublishingOrSavingIt",
                        )) {
                            phase = method
                            device.stopApp()
                            instrument(host, device, SESSION_TESTS, method, google = false)
                            record(phase, true)
                        }
                        phase = "fixture cleanup"
                    }
                    record(phase, true)
                } catch (error: IntegrationFailure) {
                    record(phase, false)
                    failures += "${device.profile.avd}: ${error.message ?: phase}"
                }
            }
            requireIntegration(failures.isEmpty(), "Google fixture failed: ${failures.joinToString("; ")}")
        }
    }
}

private fun instrument(host: HostCommands, device: IntegrationDevice, testClass: String, method: String, google: Boolean) {
    val arguments = if (google) arrayOf("-e", "hibiGoogleFixture", "true") else emptyArray()
    host.read(device.command("instrument $method", "shell", "am", "instrument", "-w", "-r",
        *arguments, "-e", "class", "$testClass#$method", RUNNER, timeoutMs = 115_000)) { result ->
        requireInstrumentationVerdict(result, testClass, method, if (google) method else null,
            safeGoogleFailureStages, "Hibi Google fixture failed at: ")
    }
}
