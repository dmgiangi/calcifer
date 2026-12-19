package io.calcifer.hibi.build

import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import io.calcifer.hibi.build.ApiRoute.*
import io.calcifer.hibi.build.FixtureMethod.*

private const val TEST_CLASS = "io.calcifer.hibi.demo.HibiBrowserTest"
private const val SHOPPING_TEST_CLASS = "io.calcifer.hibi.demo.HibiShoppingTest"
private const val SHOPPING_CONTRACT_TEST = "requestsUseTheShoppingContractAndApplyOnlyServerData"
private const val RUNNER = "$HIBI_TEST_APP/androidx.test.runner.AndroidJUnitRunner"

internal fun verifyShoppingContract(host: HostCommands, device: IntegrationDevice) {
    host.read(device.command("Shopping contract instrumentation", "shell", "am", "instrument", "-w", "-r",
        "-e", "class", SHOPPING_TEST_CLASS, RUNNER, timeoutMs = 120_000), decode = ::requireShoppingContractVerdict)
}

internal fun requireShoppingContractVerdict(output: ByteArray) {
    val lines = output.decodeToString().lineSequence().map(String::trim).toList()
    val statuses = lines.filter { it.startsWith("INSTRUMENTATION_STATUS_CODE:") }
    val tests = lines.filter { it.startsWith("INSTRUMENTATION_STATUS: test=") }
        .map { it.substringAfter('=') }
    val count = statuses.size / 2
    val summary = if (count == 1) "OK (1 test)" else "OK ($count tests)"
    requireIntegration(count > 0 && statuses.chunked(2).all {
        it == listOf("INSTRUMENTATION_STATUS_CODE: 1", "INSTRUMENTATION_STATUS_CODE: 0")
    } && tests.size == statuses.size && tests.chunked(2).all { it[0].isNotEmpty() && it[0] == it[1] } &&
        tests.toSet().size == count && SHOPPING_CONTRACT_TEST in tests &&
        lines.filter { it.startsWith("INSTRUMENTATION_STATUS: class=") } ==
            List(statuses.size) { "INSTRUMENTATION_STATUS: class=$SHOPPING_TEST_CLASS" } &&
        lines.count { it == summary } == 1 &&
        lines.filter { it.startsWith("INSTRUMENTATION_CODE:") } == listOf("INSTRUMENTATION_CODE: -1") &&
        lines.none { it == "FAILURES!!!" || it.startsWith("INSTRUMENTATION_FAILED:") ||
            it.startsWith("INSTRUMENTATION_ABORTED:") || it.startsWith("INSTRUMENTATION_RESULT: shortMsg=") },
        "HibiShoppingTest: missing or failed instrumentation verdict")
}

internal enum class Scenario(val verdict: String, val test: String, val refreshPhase: Boolean = false) {
    CATALOG("catalog", "catalogUpdate"),
    AUTHORIZED("authorized", "member"),
    CONCURRENT("concurrent", "restoreAndRenewConcurrently", true),
    RESTORED("restored", "restoreAgain", true),
    REAUTHENTICATE("reauthenticate", "restoreRejected", true),
    DENIED("denied", "nonMember"),
    SHARED_SPACES("shared-spaces", "sharedSpaces"),
    OFFLINE_CONSENT("offline-consent", "offlineConsent");
}

internal val fullIntegrationScenarios = Scenario.entries.filterNot { it == Scenario.OFFLINE_CONSENT }

// Failure text is never trusted even when it begins with the Android test's diagnostic prefix.
private val safeStages = setOf(
    "reading fixture input", "opening Hibi with the pinned English locale", "waiting for the first published catalog",
    "leaving Hibi in the background",
    "applying a newer catalog on foreground return", "restoring catalog wording after process death",
    "creating the shared space", "issuing a share code",
    "adding Italian catalog and manual items to the shared cart", "reading the shared cart in English",
    "checking a denied recipient cannot reach invitations", "checking the new recipient starts without memberships",
    "entering the share code", "checking no membership before confirmation", "confirming the invitation",
    "checking the accepted space identifier", "creating the recipient private space", "checking shared space selection in the section",
    "checking switched private space selection in the section", "leaving as the invited member", "leaving as the last member",
    "restoring the protected space after process death", "waiting for access expiry", "running concurrent protected requests",
    "restoring the protected space with the replacement credential", "requiring sign in after renewal denial",
    "checking the protected empty membership list", "creating and displaying a protected space",
    "opening the fixture Shopping cart", "changing the app language without leaving Shopping",
    "checking denied sign in cannot reach spaces", "capturing only the Hibi result screen", "opening Hibi",
    "waiting for issuer login in Chrome", "entering fixture credentials in Chrome", "submitting issuer login in Chrome",
    "waiting for Hibi callback", "exchanging or validating the returned tokens", "returning from the browser without a callback",
    "validating callback state", "checking authorization outcome", "signing out of Hibi", "signing out of the isolated issuer",
    "waiting for offline approval button", "unexpected Chrome password prompt in isolated fixture",
    "offline approval timed out with the keyboard visible", "offline approval timed out without a usable Chrome web viewport",
    "offline approval button was not exposed in the Chrome web viewport",
    "approving offline access", "waiting for Hibi callback after offline approval",
    "callback timed out with Hibi foreground and no sign-in result",
    "callback timed out with neither Chrome nor Hibi foreground", "Chrome showed a certificate error before callback",
    "callback timed out with Chrome and the keyboard visible",
    "callback timed out with Chrome foreground and no offline approval visible",
    "login timed out with Hibi foreground", "login timed out with neither Chrome nor Hibi foreground",
    "Chrome showed a certificate error at login", "Chrome setup appeared but the login form was not found",
    "Chrome exposed editable fields but not the expected login form",
    "login timed out with Chrome foreground and no login fields",
)

internal fun requireInstrumentationVerdict(output: ByteArray, scenario: Scenario, test: String = scenario.test) =
    requireInstrumentationVerdict(output, TEST_CLASS, test, scenario.verdict, safeStages)

internal fun requireInstrumentationVerdict(
    output: ByteArray, testClass: String, test: String, verdict: String?, safeFailureStages: Set<String> = emptySet(),
    failurePrefix: String = "Hibi browser flow failed at: ",
) {
    val expectedVerdicts = if (verdict == null) 0 else 1
    var starts = 0
    var finishes = 0
    var verdicts = 0
    var summary = 0
    var finalCode = 0
    var invalid = false
    var stage: String? = null
    val status = mutableMapOf<String, String>()
    val interesting = setOf("class", "test", "numtests", "hibiResult")
    for (line in output.decodeToString().lineSequence()) {
        when {
            line.startsWith("INSTRUMENTATION_STATUS: ") -> {
                val field = line.removePrefix("INSTRUMENTATION_STATUS: ")
                val key = field.substringBefore('=')
                if (key in interesting && status.put(key, field.substringAfter('=', "")) != null) invalid = true
                if (key in setOf("Error", "shortMsg")) invalid = true
            }
            line.startsWith("INSTRUMENTATION_STATUS_CODE: ") -> {
                val code = line.removePrefix("INSTRUMENTATION_STATUS_CODE: ")
                val expectedTest = status["class"] == testClass && status["test"] == test && status["numtests"] == "1"
                if (finalCode != 0) invalid = true
                when {
                    status["hibiResult"] != null -> {
                        // The app sends its own Activity.RESULT_OK (-1) status, not a runner finish.
                        if (code == "-1" && status.size == 1 && status["hibiResult"] == verdict && starts == 1 && finishes == 0) {
                            verdicts++
                        } else invalid = true
                    }
                    code == "1" && expectedTest && starts == 0 -> starts++
                    code == "0" && expectedTest && starts == 1 && verdicts == expectedVerdicts -> finishes++
                    else -> invalid = true // Includes failures, ignored tests and assumption skips.
                }
                status.clear()
            }
            line.startsWith("INSTRUMENTATION_CODE: ") -> {
                if (line == "INSTRUMENTATION_CODE: -1" && finishes == 1 && summary == 1) finalCode++ else invalid = true
            }
            line == "OK (1 test)" -> summary++
            line.startsWith("INSTRUMENTATION_FAILED:") || line.startsWith("INSTRUMENTATION_ABORTED:") ||
                line.startsWith("INSTRUMENTATION_RESULT: shortMsg=") || line == "FAILURES!!!" -> invalid = true
            else -> {
                val candidate = line.substringAfter(failurePrefix, "")
                if (candidate in safeFailureStages) stage = candidate
            }
        }
    }
    if (invalid || starts != 1 || finishes != 1 || verdicts != expectedVerdicts || summary != 1 || finalCode != 1 || status.isNotEmpty()) {
        throw IntegrationFailure(stage?.let { "$test: failed at $it" }
            ?: "$test: missing or failed instrumentation verdict")
    }
}

private fun membershipCalls(calls: List<ApiCall>) = calls.filter { it.method != GET || it.route in setOf(ACCOUNT, SPACES) }

internal fun requireServiceVerdict(scenario: Scenario, events: List<ServiceEvent>) {
    val allCalls = events.filterIsInstance<ApiCall>()
    val calls = allCalls.filterNot { it.route.publicCatalog }
    val tokens = events.filterIsInstance<TokenCall>()
    val auth = events.filterIsInstance<Authorization>()
    val approvals = auth.filter { it.method == POST }.map { it.status }
    val consentShown = auth.any { it.consentShown && it.status == 200 }
    val bootstrap = ApiCall(POST, ACCOUNT, 200)
    val listSpaces = ApiCall(GET, SPACES, 200)
    val createSpace = ApiCall(POST, SPACES, 201)
    fun requireScenario(ok: Boolean, detail: String) = requireIntegration(ok, "${scenario.verdict}: $detail")
    // In particular, a signed-in foreground request must still be credential-free.
    requireScenario(allCalls.none { it.route.publicCatalog && it.status == 400 }, "catalog request rejected")
    fun successfulCode() = TokenCall(TokenGrant.CODE, 200)
    fun refresh(status: Int) = TokenCall(TokenGrant.REFRESH, status)
    when (scenario) {
        Scenario.CATALOG -> {
            requireScenario(calls.isEmpty() && tokens.isEmpty() && auth.isEmpty(), "catalog check reached protected services")
            // Real Italian and English GET/304 pairs, followed by two in-app publications.
            // No cookies or auth are allowed on this route.
            requireScenario(allCalls == listOf(200, 304, 200, 304, 200, 200).map { ApiCall(GET, ANDROID_CATALOG, it) },
                "unexpected catalog delivery or revalidation traffic")
        }
        Scenario.AUTHORIZED -> {
            val createCart = ApiCall(POST, SHOPPING_CARTS, 201)
            requireScenario(membershipCalls(calls) == listOf(bootstrap, listSpaces, createSpace, createCart) &&
                calls.filter { it.route == SHOPPING_CARTS } == listOf(ApiCall(GET, SHOPPING_CARTS, 200), createCart),
                "unexpected protected API calls")
            requireScenario(tokens == listOf(successfulCode()), "expected exactly one successful code exchange and no refresh")
            requireScenario(consentShown && approvals == listOf(302), "expected one offline approval")
        }
        Scenario.DENIED -> {
            requireScenario(calls.isEmpty() && tokens.isEmpty() && approvals.isEmpty() && !consentShown,
                "denied login reached offline approval, token exchange or protected API")
            requireScenario(auth.any { it.method == GET && it.status == 302 }, "no issuer authorization redirect observed")
        }
        Scenario.CONCURRENT, Scenario.RESTORED, Scenario.REAUTHENTICATE -> {
            val reads = when (scenario) { Scenario.CONCURRENT -> 3; Scenario.RESTORED -> 1; else -> 0 }
            val expected = if (reads == 0) emptyList() else listOf(bootstrap) + List(reads) { listSpaces }
            requireScenario((if (reads == 0) calls else membershipCalls(calls)) == expected, "unexpected restored protected API calls")
            val expectedTokens = when (scenario) {
                Scenario.CONCURRENT -> listOf(refresh(200), refresh(200)) // restore, then one refresh shared by both requests
                Scenario.RESTORED -> listOf(refresh(200)) // use the rotated refresh credential after a second process restart
                else -> listOf(refresh(400))
            }
            requireScenario(tokens == expectedTokens && auth.isEmpty(), "unexpected refresh or interactive authorization traffic")
            if (scenario == Scenario.CONCURRENT) {
                val relevant = events.filter { it is TokenCall || (it is ApiCall && it in expected) }
                requireScenario(relevant == listOf(refresh(200), bootstrap, listSpaces, refresh(200), listSpaces, listSpaces),
                    "expected a single refresh between restoration and both concurrent API reads")
            }
        }
        Scenario.OFFLINE_CONSENT -> {
            requireScenario(tokens == List(3) { successfulCode() }, "expected three eligible code exchanges and no refresh")
            requireScenario(auth.count { it.consentShown && it.status == 200 } == 3 && approvals == List(3) { 302 },
                "expected exactly three eligible offline approvals")
            requireScenario(calls.filter { it.method != GET } == List(3) { bootstrap },
                "unexpected writes outside account bootstrap")
        }
        Scenario.SHARED_SPACES -> {
            requireScenario(tokens.filter { it.grant != TokenGrant.REFRESH } == List(3) { successfulCode() } &&
                tokens.filter { it.grant == TokenGrant.REFRESH }.all { it.status == 200 },
                "expected three eligible exchanges and only successful refreshes")
            requireScenario(consentShown && approvals == List(3) { 302 }, "expected exactly three eligible offline approvals")
            requireScenario(ApiCall(GET, SHOPPING_CATALOG_MANIFEST, 304) in allCalls,
                "the APK seed did not revalidate against the real Shopping publication")
            // A near-expiry credential may be rejected before a write; verify only completed writes.
            val writes = calls.filter { it.method != GET && it.status != 401 }
            requireScenario(writes == listOf(bootstrap, createSpace, ApiCall(POST, SHOPPING_CARTS, 201),
                ApiCall(POST, SHOPPING_ITEMS, 201), ApiCall(POST, SHOPPING_ITEMS, 201), ApiCall(POST, INVITATIONS, 201), bootstrap,
                ApiCall(POST, ACCEPT, 200), createSpace, ApiCall(POST, LEAVE, 204), bootstrap, ApiCall(POST, LEAVE, 204)),
                "unexpected shared-space writes")
        }
    }
}

internal enum class Outcome { PASS, FAIL, SKIP }
internal data class ScenarioResult(val scenario: Scenario, val outcome: Outcome, val reason: String? = null,
    val events: List<ServiceEvent> = emptyList())

internal fun hasCompleteMatrix(results: List<ScenarioResult>, expected: List<Scenario> = fullIntegrationScenarios) =
    results.size == expected.size && results.map { it.scenario }.toSet() == expected.toSet() && results.all { it.outcome == Outcome.PASS }

internal fun runScenarioMatrix(
    observations: Observations,
    record: (ScenarioResult) -> Unit,
    scenarios: List<Scenario> = fullIntegrationScenarios,
    checkScenario: (Scenario) -> Unit,
) {
    var canRenew = true
    for (scenario in scenarios) {
        if (Thread.currentThread().isInterrupted || (scenario.refreshPhase && !canRenew)) {
            record(ScenarioResult(scenario, Outcome.SKIP, "Required preceding phase did not complete"))
            continue
        }
        val start = observations.mark()
        try {
            checkScenario(scenario)
            record(ScenarioResult(scenario, Outcome.PASS, events = observations.since(start)))
        } catch (error: IntegrationFailure) {
            if (scenario == Scenario.AUTHORIZED || scenario.refreshPhase) canRenew = false
            val events = try { observations.since(start) } catch (_: IntegrationFailure) { emptyList() }
            record(ScenarioResult(scenario, Outcome.FAIL, error.message, events))
        }
    }
}

internal fun runFixtureScenarios(
    host: HostCommands,
    device: IntegrationDevice,
    session: FixtureSession,
    report: Path,
    scenarios: List<Scenario>,
    record: (ScenarioResult) -> Unit,
) = runScenarioMatrix(session.observations, record, scenarios) { scenario ->
    when (scenario) {
        Scenario.CATALOG -> device.pinFixtureEnglish()
        Scenario.AUTHORIZED -> session.stage(device, Login.MEMBER)
        Scenario.DENIED -> session.stage(device, Login.NONMEMBER)
        Scenario.SHARED_SPACES, Scenario.OFFLINE_CONSENT -> session.stage(device, Login.CREATOR, Login.RECIPIENT, Login.NONMEMBER)
        Scenario.REAUTHENTICATE -> safeStep("Reject the disposable issuer generation") {
            session.redis.invalidateGeneration()
            device.stopApp()
        }
        else -> device.stopApp()
    }
    val start = session.observations.mark()
    fun runTest(test: String = scenario.test) {
        val lifetime = if (scenario.refreshPhase) listOf("-e", "hibiAccessSeconds", "$ACCESS_SECONDS") else emptyList()
        host.read(device.command("instrumentation $test", "shell", "am", "instrument", "-w", "-r",
            "-e", "hibiIsolatedFixture", "true", *lifetime.toTypedArray(), "-e", "class", "$TEST_CLASS#$test", RUNNER,
            timeoutMs = if (scenario == Scenario.SHARED_SPACES || scenario == Scenario.OFFLINE_CONSENT) 300_000 else 120_000)) {
            requireInstrumentationVerdict(it, scenario, test)
        }
    }
    if (scenario == Scenario.CATALOG) {
        val baseline = session.verifyPublishedCatalogs()
        session.checkWithCatalogPublication(baseline) { runTest() }
        requireServiceVerdict(scenario, session.observations.since(start))
        // Disable the override before force-stopping. The next process must display the
        // cached wording even though the only server now offers the older real catalog.
        device.stopApp()
        runTest("catalogRelaunch")
    } else {
        runTest()
        requireServiceVerdict(scenario, session.observations.since(start))
    }
    if (scenario in setOf(Scenario.AUTHORIZED, Scenario.DENIED)) {
        writeAppScreenshot(host, device, report.resolve("${device.profile.serial}-${scenario.verdict}.png"))
    }
}

private fun writeAppScreenshot(host: HostCommands, device: IntegrationDevice, file: Path) {
    host.read(device.command("read Hibi result window", "exec-out", "run-as", HIBI_APP, "cat", "cache/hibi-result.png"),
        16 * 1024 * 1024) { bytes ->
        safeStep("Write Hibi result window") {
            val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
            requireIntegration(bytes.size >= 24 && bytes.copyOfRange(0, 8).contentEquals(png), "Missing Hibi result screenshot")
            val dimensions = java.nio.ByteBuffer.wrap(bytes, 16, 8)
            requireIntegration(dimensions.int in 1..2160 && dimensions.int in 1..3840, "Unexpected Hibi result screenshot size")
            // Only the instrumented Hibi Activity window is exported. Re-encode to discard PNG metadata.
            val image = ImageIO.read(ByteArrayInputStream(bytes)) ?: throw IntegrationFailure("Invalid Hibi result screenshot")
            Files.createFile(file, PRIVATE_FILE)
            requireIntegration(ImageIO.write(image, "png", file.toFile()), "Could not encode Hibi result screenshot")
        }
    }
}
