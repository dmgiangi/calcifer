package io.calcifer.hibi.build

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isExecutable
import kotlin.io.path.isRegularFile

@UntrackedTask(because = "Verifies real services on explicitly selected disposable emulators")
public abstract class VerifyHibiIntegration : DefaultTask() {
    @get:InputFile public abstract val adbExecutable: RegularFileProperty
    @get:InputFile public abstract val integrationApk: RegularFileProperty
    @get:InputFile public abstract val instrumentationApk: RegularFileProperty
    @get:Internal public abstract val repositoryRoot: DirectoryProperty
    @get:OutputDirectory public abstract val reportDirectory: DirectoryProperty
    @get:Input public abstract val serials: ListProperty<String>
    @get:Input public abstract val expectedProfiles: MapProperty<String, String>
    @get:Input public abstract val consentOnly: Property<Boolean>
    @get:Internal public abstract val integrationService: Property<HibiIntegrationService>

    init {
        serials.convention(emptyList())
        expectedProfiles.convention(emptyMap())
        consentOnly.convention(false)
    }

    @TaskAction
    public fun verify() {
        try {
            integrationService.get().verify(
                serials.get(), expectedProfiles.get(), adbExecutable.get().asFile.toPath(), integrationApk.get().asFile.toPath(),
                instrumentationApk.get().asFile.toPath(), repositoryRoot.get().asFile.toPath(),
                reportDirectory.get().asFile.toPath(), consentOnly.get(), logger::lifecycle,
            )
        } catch (error: IntegrationFailure) {
            // Do not expose causes from child processes, transport, or device responses.
            throw GradleException(error.message ?: "Hibi integration failed")
        }
    }
}

/** Register with maxParallelUsages = 1 and declare usesService on each integration task. */
public abstract class HibiIntegrationService : BuildService<BuildServiceParameters.None>, AutoCloseable {
    private var active: OwnedResources? = null
    private val host = LocalCommands()

    @Synchronized
    internal fun verify(
        serials: List<String>, expectedProfiles: Map<String, String>, adb: Path, apk: Path, testApk: Path, root: Path,
        reportDirectory: Path, consentOnly: Boolean, log: (String) -> Unit,
    ) {
        val report = safeStep("Create Hibi integration report directory") {
            Files.createDirectories(reportDirectory)
            Files.createTempDirectory(reportDirectory, "run.", PRIVATE_DIR)
        }
        log("Hibi integration report: ${report.fileName}")
        val scenarios = if (consentOnly) listOf(Scenario.OFFLINE_CONSENT) else fullIntegrationScenarios
        val targets = mutableListOf<TargetReport>()
        val failures = mutableListOf<String>()
        fun recordFailure(error: IntegrationFailure, into: MutableList<String>) {
            for (failure in listOf(error) + error.suppressed.filterIsInstance<IntegrationFailure>()) {
                val message = failure.message ?: "Hibi integration failed"
                into += message
                log(message)
            }
        }
        try {
            IntegrationProfile.validateSelection(serials, expectedProfiles)
            val adbPath = adb.toAbsolutePath()
            requireIntegration(adbPath.isRegularFile() && adbPath.isExecutable(), "ADB executable is unavailable")
            requireIntegration(apk.isRegularFile() && testApk.isRegularFile(), "Both integration APKs must exist")
            val run = OwnedResources()
            active = run
            run.use {
                val lock = takeHostLock()
                it.own("release integration host lock", lock::close)
                // Resolve all pinned identities and reject a wrong second target before any mutation.
                val profiles = serials.map { IntegrationProfile.discover(host, adbPath, it, expectedProfiles[it]) }
                targets += profiles.map { TargetReport(it, scenarios) }
                requireIntegration(profiles.map { it.avd }.distinct().size == profiles.size, "Select each pinned AVD profile only once")
                val devices = profiles.map { IntegrationDevice(host, adbPath, it) }
                devices.forEach(IntegrationDevice::preflight)
                val binaries = prepareIntegrationHost(host, root.toAbsolutePath().normalize())
                for ((device, target) in devices.zip(targets)) {
                    if (Thread.currentThread().isInterrupted) break
                    try {
                        safeStep("${device.profile.serial}: disposable fixture setup") {
                            OwnedResources().use { owned ->
                                val session = startFixture(host, binaries, owned)
                                device.prepare(owned, session.tls.ca, session.tls.caName, apk.toAbsolutePath(), testApk.toAbsolutePath())
                                verifyShoppingContract(host, device)
                                target.shoppingContractPassed = true
                                log("${device.profile.serial}: shopping-contract pass")
                                runFixtureScenarios(host, device, session, report, scenarios) { result ->
                                    target.results += result
                                    log("${device.profile.serial}: ${result.scenario.verdict} ${result.outcome.name.lowercase()}" +
                                        (result.reason?.let { ": $it" } ?: ""))
                                }
                            }
                        }
                    } catch (error: IntegrationFailure) {
                        recordFailure(error, target.failures)
                    }
                }
            }
        } catch (error: IntegrationFailure) {
            recordFailure(error, failures)
        } finally {
            active = null
            safeStep("Write Hibi integration report") { writeReport(report, targets, failures, consentOnly) }
        }
        requireIntegration(failures.isEmpty() && targets.isNotEmpty() && targets.all { it.passed },
            "Hibi integration failed; see ${report.fileName}/results.json")
    }

    @Synchronized
    override fun close() {
        active?.close()
        active = null
    }
}

private data class TargetReport(val profile: IntegrationProfile, val scenarios: List<Scenario>,
    val results: MutableList<ScenarioResult> = mutableListOf(), val failures: MutableList<String> = mutableListOf(),
    var shoppingContractPassed: Boolean = false) {
    val passed get() = shoppingContractPassed && failures.isEmpty() && hasCompleteMatrix(results, scenarios)
}

private fun writeReport(directory: Path, targets: List<TargetReport>, failures: List<String>, consentOnly: Boolean) {
    fun strings(values: List<String>) = values.joinToString(",", "[", "]", transform = ::jsonString)
    val targetsJson = targets.joinToString(",\n", "[", "]") { target ->
        val rows = target.results.joinToString(",\n", "[", "]") { row ->
            val events = row.events.joinToString(",", "[", "]") { event ->
                when (event) {
                    is ApiCall -> """{"method":"${event.method}","route":"${event.route.label}","status":${event.status}}"""
                    is Authorization -> """{"authorization":"${event.method}","status":${event.status},"consentShown":${event.consentShown}}"""
                    is TokenCall -> """{"grant":"${event.grant.name.lowercase()}","status":${event.status}}"""
                }
            }
            val reason = row.reason?.let(::jsonString) ?: "null"
            """{"scenario":"${row.scenario.verdict}","result":"${row.outcome.name.lowercase()}","reason":$reason,"observations":$events}"""
        }
        val profile = target.profile
        val missing = target.scenarios.filter { needed -> target.results.none { it.scenario == needed } }.map { it.verdict }
        """{"serial":"${profile.serial}","avd":"${profile.avd}","api":${profile.api},"passed":${target.passed},"shoppingContractPassed":${target.shoppingContractPassed},"failures":${strings(target.failures)},"missing":${strings(missing)},"scenarios":$rows}"""
    }
    val passed = targets.isNotEmpty() && targets.all { it.passed } && failures.isEmpty()
    val file = Files.createFile(directory.resolve("results.json"), PRIVATE_FILE)
    val mode = if (consentOnly) "offline-consent" else "full"
    Files.writeString(file, """{"mode":"$mode","passed":$passed,"failures":${strings(failures)},"targets":$targetsJson}""" + "\n")
}
