package io.calcifer.hibi.build

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import io.calcifer.hibi.build.ApiRoute.*
import io.calcifer.hibi.build.FixtureMethod.*

/** Dependency-free host tests. These never invoke the Android SDK or mutate a device. */
public object HibiIntegrationSelfTest {
    @JvmStatic
    public fun main(args: Array<String>) {
        selectionAndReadOnlyPreflight()
        partialDeviceStartupCleansUp()
        failedFixtureInstallRemovesChromeFlags()
        failedContainerStartCleansOnlyOwnedContainer()
        successfulAndFailedInstrumentationCleanUp()
        stagingPinsOnlyFixtureLocale()
        cleanupPreservesFailureAndRunsAllFinalizers()
        readinessHonorsDeadlineAndEarlyProcessExit()
        redisStartupRetriesAnEarlyClose()
        subprocessFailureDoesNotExposeInputOrOutput()
        instrumentationAndMatrixFailClosed()
        shoppingContractInstrumentationFailsClosed()
        serviceVerdictsRequireRealTraffic()
        loopbackTlsAndRouting()
        println("Hibi integration host tests passed")
    }

    private val api36 = IntegrationProfile("emulator-5554", "hibi-api36", 36, "BE2A.250530.026.F3", "13894323")
    private val api37 = IntegrationProfile("emulator-5556", "hibi-api37", 37, "CE2A.260420.051.A3", "16571990")
    private val fakeAdb = Path.of("/no-adb-in-host-tests")
    private val fakeApk = Path.of("/test.apk")
    private val fakeCa = Path.of("/ca.pem")

    private fun failure(expected: String, act: () -> Unit): IntegrationFailure {
        val error = runCatching(act).exceptionOrNull()
        check(error is IntegrationFailure && error.message.orEmpty().contains(expected)) { "Expected failure for $expected" }
        return error
    }

    private fun selectionAndReadOnlyPreflight() {
        IntegrationProfile.validateSelection(listOf(api37.serial, api36.serial), mapOf(api36.serial to api36.avd))
        for (serials in listOf(emptyList(), listOf("physical-device"), listOf("emulator-99999"), listOf(api36.serial, api36.serial))) {
            failure("") { IntegrationProfile.validateSelection(serials, emptyMap()) }
        }
        failure("Expected profiles") { IntegrationProfile.validateSelection(listOf(api36.serial), mapOf(api37.serial to api37.avd)) }
        val good = FakeDevice(api37)
        check(IntegrationProfile.discover(good, fakeAdb, api37.serial) == api37)
        failure("expected AVD") { IntegrationProfile.discover(good, fakeAdb, api37.serial, api36.avd) }
        val unknown = FakeDevice(api36, wrong = mapOf("AVD name" to "personal-device\nOK"))
        failure("dedicated") { IntegrationProfile.discover(unknown, fakeAdb, api36.serial) }
        check(good.mutations.isEmpty() && unknown.mutations.isEmpty())
        val wrongTargets = listOf(
            FakeDevice(api36, wrong = mapOf("ADB state" to "offline")),
            FakeDevice(api36, wrong = mapOf("AVD name" to "${api37.avd}\nOK")),
            FakeDevice(api36, wrong = mapOf("SDK" to "37")),
            FakeDevice(api36, wrong = mapOf("image revision" to "unknown")),
            FakeDevice(api36, wrong = mapOf("build type" to "user")),
            FakeDevice(api36, wrong = mapOf("Wi-Fi" to "1")),
            FakeDevice(api36, wrong = mapOf("reverse list" to "UsbFfs tcp:$FIXTURE_PORT tcp:9999")),
            FakeDevice(api36, wrong = mapOf("fixture packages" to "package:$HIBI_TEST_APP")),
            FakeDevice(api37, wrong = mapOf("Chrome package" to "")),
            FakeDevice(api37, wrong = mapOf("Chrome command line" to "present")),
        )
        for (invalid in wrongTargets) {
            failure("${invalid.profile.serial}") {
                OwnedResources().use { invalid.device.prepare(it, fakeCa, "0123abcd.0", fakeApk, fakeApk) }
            }
            check(invalid.mutations.isEmpty())
        }
        val ok = FakeDevice(api36, wrong = mapOf("reverse list" to "UsbFfs tcp:7777 tcp:$FIXTURE_PORT"))
        ok.device.preflight()
        check(ok.mutations.isEmpty() && ok.reads.containsAll(listOf("ADB state", "AVD name", "Chrome package")))
    }

    private fun partialDeviceStartupCleansUp() {
        val host = FakeDevice(api36, failedMutation = "push fixture CA")
        failure("push fixture CA") {
            OwnedResources().use { resources ->
                resources.own("stop issuer") { host.mutations += "stop issuer" }
                resources.own("stop API") { host.mutations += "stop API" }
                host.device.prepare(resources, fakeCa, "0123abcd.0", fakeApk, fakeApk)
            }
        }
        check(host.mutations.takeLast(5) == listOf("remove fixture CA", "restore non-root ADB", "wait for ADB", "stop API", "stop issuer"))
        check("remove fixture reverse" !in host.mutations && "uninstall fixture package" !in host.mutations)
    }

    private fun failedFixtureInstallRemovesChromeFlags() {
        val host = FakeDevice(api36, failedMutation = "install fixture package")
        failure("install fixture package") {
            OwnedResources().use { host.device.prepare(it, fakeCa, "0123abcd.0", fakeApk, fakeApk) }
        }
        check(host.mutations.filter { "Chrome command line" in it } ==
            listOf("install fixture Chrome command line", "remove fixture Chrome command line"))
    }

    private fun failedContainerStartCleansOnlyOwnedContainer() {
        val id = "a".repeat(64)
        val actions = mutableListOf<String>()
        var containerName = ""
        var ownership = ""
        val host = object : HostCommands {
            override fun run(command: Command) {
                check(command.args.take(3) == listOf("docker", "--host", "unix:///var/run/docker.sock"))
                val args = command.args.drop(3)
                actions += args.first()
                when (args.first()) {
                    "create" -> {
                        check("--pull=never" in args && args.windowed(2).any { it == listOf("--log-driver=none", "--name") })
                        containerName = args[args.indexOf("--name") + 1]
                        ownership = args[args.indexOf("--label") + 1]
                        check(containerName.startsWith("hibi-integration-redis-") && ownership.startsWith("io.calcifer.hibi.integration="))
                    }
                    "start" -> {
                        check(args == listOf("start", containerName))
                        throw IntegrationFailure("Controlled Docker start failure")
                    }
                    "rm" -> check(args == listOf("rm", "--force", "--volumes", id))
                    else -> error("Unexpected Docker action")
                }
            }

            override fun <T> read(command: Command, limit: Int, decode: (ByteArray) -> T): T {
                actions += "inspect ownership"
                check("label=$ownership" in command.args && "name=^/$containerName\$" in command.args)
                return decode("$id\n".encodeToByteArray())
            }

            override fun start(command: Command): Process = error("Unexpected process launch")
        }
        failure("Controlled Docker start failure") {
            OwnedResources().use { LocalDocker(host).create(it, "Redis", "fixture-image") }
        }
        check(actions == listOf("create", "start", "inspect ownership", "rm"))
    }

    private fun successfulAndFailedInstrumentationCleanUp() {
        for (instrumentationFails in listOf(false, true)) {
            val host = FakeDevice(api37)
            val error = runCatching {
                OwnedResources().use { owned ->
                    owned.own("container") { host.mutations += "remove disposable container" }
                    host.device.prepare(owned, fakeCa, "0123abcd.0", fakeApk, fakeApk)
                    if (instrumentationFails) requireInstrumentationVerdict(byteArrayOf(), Scenario.AUTHORIZED)
                }
            }.exceptionOrNull()
            check((error is IntegrationFailure) == instrumentationFails)
            check(host.uninstalled == listOf(HIBI_TEST_APP, HIBI_APP))
            check(host.mutations.takeLast(7) == listOf("clear fixture app data", "remove fixture Chrome command line",
                "remove fixture reverse", "remove fixture CA", "restore non-root ADB", "wait for ADB", "remove disposable container"))
        }
    }

    private fun stagingPinsOnlyFixtureLocale() {
        val host = FakeDevice(api37)
        host.device.stageLogins(emptyList())
        check(host.mutations == listOf("clear fixture app data", "clear fixture app data",
            "pin fixture app language", "stage fixture logins"))
    }

    private fun cleanupPreservesFailureAndRunsAllFinalizers() {
        val calls = mutableListOf<String>()
        val scope = OwnedResources()
        val error = failure("startup failure") {
            scope.use {
                it.own("first resource") { calls += "first" }
                it.own("second resource") { calls += "second"; error("unapproved diagnostic") }
                throw IntegrationFailure("startup failure")
            }
        }
        scope.close() // idempotent
        check(calls == listOf("second", "first"))
        check(error.suppressed.single().message == "Cleanup failed: second resource")
    }

    private fun readinessHonorsDeadlineAndEarlyProcessExit() {
        var elapsed = 0L
        val budgets = mutableListOf<Long>()
        fun clock() = TimeUnit.MILLISECONDS.toNanos(elapsed)
        awaitReady("test readiness", 500, nanoTime = ::clock, pause = { elapsed += it }) { remaining ->
            budgets += remaining
            budgets.size == 3
        }
        check(budgets == listOf(500L, 350L, 200L))
        elapsed = 0
        failure("did not become ready") {
            awaitReady("test readiness", 320, nanoTime = ::clock, pause = { elapsed += it }) { false }
        }
        check(elapsed == 320L)
        failure("exited at startup") { awaitReady("test process", 5_000, processAlive = { false }) { error("probed dead process") } }
        val host = LocalCommands()
        val process = host.start(Command("start supervised test process", listOf("/bin/sleep", "30")))
        OwnedResources().use { it.own("test process") { LocalCommands.stop(process) }; check(process.isAlive) }
        check(!process.isAlive)
        failure("timed out") { host.run(Command("bounded test process", listOf("/bin/sleep", "30"), timeoutMs = 50)) }
    }

    private fun redisStartupRetriesAnEarlyClose() {
        ServerSocket().use { listener ->
            listener.bind(InetSocketAddress("127.0.0.1", 0))
            val replies = listOf("+OK\r", "-WRONGPASS\r\n")
            val server = java.util.concurrent.FutureTask {
                for (reply in replies) {
                    listener.accept().use { socket ->
                        socket.soTimeout = 1_000
                        val request = "*3\r\n\$4\r\nAUTH\r\n\$12\r\nhibi-fixture\r\n\$4\r\ntest\r\n"
                        check(socket.getInputStream().readNBytes(request.length).size == request.length)
                        socket.getOutputStream().write(reply.encodeToByteArray())
                    }
                }
            }
            Thread(server).apply { isDaemon = true; start() }
            val redis = RedisFixture(listener.localPort, "test")
            check(!redis.ready(1_000))
            failure("Redis fixture authentication failed") { redis.ready(1_000) }
            server.get(2, TimeUnit.SECONDS)
        }
    }

    private fun subprocessFailureDoesNotExposeInputOrOutput() {
        val marker = "not-a-real-credential"
        val command = Command("safe subprocess label", listOf("/bin/cat"), input = marker.encodeToByteArray())
        val error = failure("safe subprocess label failed") {
            LocalCommands().read(command) { throw IllegalArgumentException(it.decodeToString()) }
        }
        check(error.cause == null && marker !in error.toString() && marker !in command.toString())
    }

    private fun instrumentationAndMatrixFailClosed() {
        val scenario = Scenario.AUTHORIZED
        fun status(code: Int) = """
            INSTRUMENTATION_STATUS: class=io.calcifer.hibi.demo.HibiBrowserTest
            INSTRUMENTATION_STATUS: numtests=1
            INSTRUMENTATION_STATUS: test=member
            INSTRUMENTATION_STATUS_CODE: $code
        """.trimIndent()
        val verdict = "INSTRUMENTATION_STATUS: hibiResult=authorized\nINSTRUMENTATION_STATUS_CODE: -1"
        val ending = "OK (1 test)\nINSTRUMENTATION_CODE: -1"
        fun protocol(vararg blocks: String) = blocks.joinToString("\n").encodeToByteArray()
        requireInstrumentationVerdict(protocol(status(1), verdict, status(0), ending), scenario)
        val invalid = listOf(
            protocol(status(1), status(0), ending),
            protocol(status(1), verdict, status(-2), ending),
            protocol(status(1), verdict, status(-4), ending),
            protocol(status(1), verdict, verdict, status(0), ending),
            protocol(status(1), verdict.replace("authorized", "denied"), status(0), ending),
            protocol(status(1), verdict, status(0), "OK (1 test)"),
            protocol(status(1), verdict, status(0), ending, "INSTRUMENTATION_FAILED: unexpected"),
        )
        invalid.forEach { output -> failure("missing or failed") { requireInstrumentationVerdict(output, scenario) } }
        val browserStage = "login timed out with Chrome foreground and no login fields"
        val unsafeStage = protocol("AssertionError: Hibi browser flow failed at: $browserStage (not a public stage)")
        check(browserStage !in failure("member") { requireInstrumentationVerdict(unsafeStage, scenario) }.toString())
        for (stage in listOf("capturing only the Hibi result screen", browserStage,
            "offline approval timed out without a usable Chrome web viewport")) {
            failure("failed at $stage") {
                requireInstrumentationVerdict(protocol("AssertionError: Hibi browser flow failed at: $stage"), scenario)
            }
        }
        val outcomes = mutableListOf<ScenarioResult>()
        runScenarioMatrix(Observations(), outcomes::add) { if (it == scenario) throw IntegrationFailure("test fail") }
        check(outcomes.map { it.outcome } == listOf(Outcome.PASS, Outcome.FAIL, Outcome.SKIP, Outcome.SKIP,
            Outcome.SKIP, Outcome.PASS, Outcome.PASS))
        val passing = fullIntegrationScenarios.map { ScenarioResult(it, Outcome.PASS) }
        check(!hasCompleteMatrix(outcomes) && hasCompleteMatrix(passing) && !hasCompleteMatrix(passing.dropLast(1)))
        check(!hasCompleteMatrix(passing.dropLast(1) + passing.first()))
        val consentOnly = listOf(Scenario.OFFLINE_CONSENT)
        val isolated = mutableListOf<ScenarioResult>()
        runScenarioMatrix(Observations(), isolated::add, consentOnly) { check(it == Scenario.OFFLINE_CONSENT) }
        check(hasCompleteMatrix(isolated, consentOnly) && !hasCompleteMatrix(isolated))
    }

    private fun shoppingContractInstrumentationFailsClosed() {
        val className = "io.calcifer.hibi.demo.HibiShoppingTest"
        val contractTest = "requestsUseTheShoppingContractAndApplyOnlyServerData"
        fun test(method: String, endCode: Int = 0) = listOf(1, endCode).joinToString("\n") { code -> """
            INSTRUMENTATION_STATUS: class=$className
            INSTRUMENTATION_STATUS: numtests=2
            INSTRUMENTATION_STATUS: test=$method
            INSTRUMENTATION_STATUS_CODE: $code
        """.trimIndent() }
        val otherTest = test("validationFailurePreservesTheLastVerifiedSnapshot")
        val ending = "OK (2 tests)\nINSTRUMENTATION_CODE: -1"
        val passing = "${test(contractTest)}\n$otherTest\n$ending"
        val adbReplies = listOf(
            passing,
            passing.replace("$className", "io.calcifer.hibi.demo.HibiBrowserTest"),
            "$otherTest\nOK (1 test)\nINSTRUMENTATION_CODE: -1",
            "${test(contractTest, -2)}\n$otherTest\nFAILURES!!!\nINSTRUMENTATION_CODE: -1",
            "${test(contractTest, -3)}\n$otherTest\n$ending",
            passing.substringBefore("\nINSTRUMENTATION_CODE:"),
            "$passing\nINSTRUMENTATION_ABORTED: unexpected",
            "OK (0 tests)\nINSTRUMENTATION_CODE: -1",
        )
        for ((index, reply) in adbReplies.withIndex()) {
            val label = "Shopping contract instrumentation"
            val host = FakeDevice(api36, wrong = mapOf(label to reply),
                expectedShoppingCommand = listOf("shell", "am", "instrument", "-w", "-r", "-e", "class", className,
                    "$HIBI_TEST_APP/androidx.test.runner.AndroidJUnitRunner"))
            if (index == 0) verifyShoppingContract(host, host.device)
            else failure("HibiShoppingTest: missing or failed") { verifyShoppingContract(host, host.device) }
            check(host.reads == listOf(label) && host.mutations.isEmpty())
        }
    }

    private fun serviceVerdictsRequireRealTraffic() {
        val auth = Authorization(GET, 200, true)
        val approval = Authorization(POST, 302, false)
        val code = TokenCall(TokenGrant.CODE, 200)
        val refresh = TokenCall(TokenGrant.REFRESH, 200)
        val account = ApiCall(POST, ACCOUNT, 200)
        val read = ApiCall(GET, SPACES, 200)
        val create = ApiCall(POST, SPACES, 201)
        val catalog = ApiCall(GET, ANDROID_CATALOG, 200)
        val catalogCalls = listOf(200, 304, 200, 304, 200, 200).map { ApiCall(GET, ANDROID_CATALOG, it) }
        requireServiceVerdict(Scenario.CATALOG, catalogCalls)
        failure("catalog delivery") { requireServiceVerdict(Scenario.CATALOG, catalogCalls.dropLast(1)) }
        failure("protected services") { requireServiceVerdict(Scenario.CATALOG, catalogCalls + account) }
        val shoppingRead = ApiCall(GET, SHOPPING_CARTS, 200)
        val shoppingWrite = ApiCall(POST, SHOPPING_CARTS, 201)
        val initial = listOf<ServiceEvent>(auth, approval, code, account, read, create, shoppingRead, shoppingWrite)
        requireServiceVerdict(Scenario.AUTHORIZED, initial + catalog)
        failure("unexpected protected API calls") { requireServiceVerdict(Scenario.AUTHORIZED, initial + shoppingRead) }
        failure("catalog request rejected") { requireServiceVerdict(Scenario.AUTHORIZED, initial + catalog.copy(status = 400)) }
        failure("code exchange") { requireServiceVerdict(Scenario.AUTHORIZED, initial - code) }
        failure("offline approval") { requireServiceVerdict(Scenario.AUTHORIZED, initial - approval) }
        failure("denied login") { requireServiceVerdict(Scenario.DENIED, listOf(code)) }
        failure("no issuer") { requireServiceVerdict(Scenario.DENIED, emptyList()) }
        requireServiceVerdict(Scenario.DENIED, listOf(Authorization(GET, 302, false), catalog))
        val concurrent = listOf(refresh, account, read, refresh, read, read)
        requireServiceVerdict(Scenario.CONCURRENT, concurrent)
        failure("refresh") { requireServiceVerdict(Scenario.CONCURRENT, concurrent + refresh) }
        failure("between restoration") { requireServiceVerdict(Scenario.CONCURRENT, listOf(refresh, refresh, account, read, read, read)) }
        requireServiceVerdict(Scenario.RESTORED, listOf(refresh, account, read))
        requireServiceVerdict(Scenario.REAUTHENTICATE, listOf(TokenCall(TokenGrant.REFRESH, 400)))
        failure("unexpected refresh") { requireServiceVerdict(Scenario.REAUTHENTICATE, listOf(refresh)) }
        val isolatedConsent = (1..3).flatMap { listOf(auth, approval, code, account) }
        requireServiceVerdict(Scenario.OFFLINE_CONSENT, isolatedConsent)
        failure("offline approvals") { requireServiceVerdict(Scenario.OFFLINE_CONSENT, isolatedConsent - approval) }
        failure("unexpected writes") { requireServiceVerdict(Scenario.OFFLINE_CONSENT, isolatedConsent + shoppingWrite) }
        val shoppingManifest = ApiCall(GET, SHOPPING_CATALOG_MANIFEST, 304)
        val shoppingItem = ApiCall(POST, SHOPPING_ITEMS, 201)
        val shared = listOf(auth, approval, code, account, create, shoppingManifest, shoppingWrite, shoppingItem, shoppingItem,
            ApiCall(POST, INVITATIONS, 201), auth, approval, code, account, ApiCall(POST, ACCEPT, 200), create,
            ApiCall(POST, LEAVE, 204), auth, approval, code, account, ApiCall(POST, LEAVE, 204))
        requireServiceVerdict(Scenario.SHARED_SPACES, shared)
        failure("shared-space writes") { requireServiceVerdict(Scenario.SHARED_SPACES, shared.dropLast(1)) }
        failure("did not revalidate") { requireServiceVerdict(Scenario.SHARED_SPACES, shared - shoppingManifest) }
    }

    private fun loopbackTlsAndRouting() {
        val dir = Files.createTempDirectory("hibi-host-test.", PRIVATE_DIR)
        OwnedResources().use { owned ->
            owned.own("remove host test TLS material") {
                Files.walk(dir).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
            }
            fun upstream(label: String, configure: (HttpServer) -> Unit): Int {
                val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 2)
                owned.own(label) { server.stop(0) }
                configure(server)
                server.start()
                return server.address.port
            }
            val issuerPort = upstream("test issuer") { issuer ->
                issuer.createContext(JWKS_PATH) { exchange ->
                    exchange.sendResponseHeaders(200, 11)
                    exchange.responseBody.use { it.write("{\"keys\":[]}".encodeToByteArray()) }
                }
                issuer.createContext("/oauth2/authorize") { exchange ->
                    exchange.responseHeaders.add("Set-Cookie", "fixture1=one")
                    exchange.responseHeaders.add("Set-Cookie", "fixture2=two")
                    exchange.responseHeaders.add("Location", "io.calcifer.hibi.fixture:/oauth2/callback")
                    exchange.sendResponseHeaders(302, -1)
                    exchange.close()
                }
                issuer.createContext("/oauth2/token") { exchange ->
                    val valid = exchange.requestMethod == "POST" &&
                        exchange.requestBody.use { it.readNBytes(128).decodeToString() } == "grant_type=refresh_token&refresh_token=test-value"
                    exchange.sendResponseHeaders(if (valid) 400 else 422, -1)
                    exchange.close()
                }
            }
            val catalogs = listOf("en", "it").associateWith { locale ->
                val body = """{"locale":"$locale","schemaVersion":1,"revision":17,"messages":{"auth.sign_in":"$locale"}}"""
                Files.writeString(dir.resolve("$locale.json"), body)
                body.encodeToByteArray()
            }
            val apiPort = upstream("test API") { api ->
                api.createContext("/") { exchange ->
                    exchange.sendResponseHeaders(418, -1) // Makes accidental API exposure distinguishable from an issuer 404.
                    exchange.close()
                }
                api.createContext("/api/v1/spaces") { exchange ->
                    exchange.sendResponseHeaders(401, -1)
                    exchange.close()
                }
                api.createContext(ANDROID_CATALOG_PATH) { exchange ->
                    val locale = exchange.requestURI.rawQuery?.removePrefix("locale=")
                    val bytes = catalogs[locale]
                    val etag = "\"test-$locale\""
                    when {
                        exchange.requestMethod != "GET" || exchange.requestURI.rawPath != ANDROID_CATALOG_PATH ->
                            exchange.sendResponseHeaders(418, -1)
                        bytes == null -> exchange.sendResponseHeaders(404, -1)
                        else -> {
                            exchange.responseHeaders.set("ETag", etag)
                            exchange.responseHeaders.set("Content-Language", locale)
                            exchange.responseHeaders.set("Cache-Control", "public, no-cache")
                            exchange.responseHeaders.set("Content-Type", "application/json")
                            if (exchange.requestHeaders.getFirst("If-None-Match") == etag) exchange.sendResponseHeaders(304, -1)
                            else {
                                exchange.sendResponseHeaders(200, bytes.size.toLong())
                                exchange.responseBody.write(bytes)
                            }
                        }
                    }
                    exchange.close()
                }
            }
            val tls = generateFixtureTls(LocalCommands(), dir)
            val events = Observations()
            FixtureProxy(tls.tls, issuerPort, apiPort, events, port = 0).use { proxy ->
                val origin = "https://localhost:${proxy.localPort}"
                check(readFixtureJwks(tls.tls, origin, timeoutMs = 1_500)?.decodeToString() == "{\"keys\":[]}")
                check(readFixtureJwks(tls.tls, "https://127.0.0.1:${proxy.localPort}", timeoutMs = 1_500) == null)
                fun request(path: String, checkResponse: (HttpsURLConnection) -> Unit) {
                    val conn = URI.create("$origin$path").toURL().openConnection(Proxy.NO_PROXY) as HttpsURLConnection
                    conn.sslSocketFactory = tls.tls.socketFactory
                    conn.instanceFollowRedirects = false
                    conn.connectTimeout = 1_500
                    conn.readTimeout = 1_500
                    try { checkResponse(conn) } finally { conn.disconnect() }
                }
                request("/oauth2/authorize") {
                    check(it.responseCode == 302 && it.getHeaderField("Location") == "io.calcifer.hibi.fixture:/oauth2/callback")
                    check(it.headerFields.entries.first { (name) -> name.equals("set-cookie", true) }.value.toSet() ==
                        setOf("fixture1=one", "fixture2=two"))
                }
                request("/oauth2/token") {
                    it.requestMethod = "POST"
                    it.doOutput = true
                    it.outputStream.use { body -> body.write("grant_type=refresh_token&refresh_token=test-value".encodeToByteArray()) }
                    check(it.responseCode == 400)
                }
                val id = "12345678-1234-1234-1234-123456789abc"
                request("/api/v1/spaces/$id/shopping/carts/$id/items/$id") { check(it.responseCode == 401) }
                val calls = events.since(0)
                check(calls == listOf(Authorization(GET, 302, false), TokenCall(TokenGrant.REFRESH, 400), ApiCall(GET, SHOPPING_ITEM, 401)))
                check("test-value" !in calls.toString() && id !in calls.toString())
                check(ApiRoute.match("/api/v1/spaces/not-an-id") == null)

                val catalogStart = events.mark()
                check(verifyFixtureCatalogs(tls.tls, dir, origin) == 17L)
                check(events.since(catalogStart) == listOf(200, 304, 200, 304).map { ApiCall(GET, ANDROID_CATALOG, it) })
                val english = "$ANDROID_CATALOG_PATH?locale=en"
                for (method in listOf("HEAD", "POST", "DELETE")) request(english) {
                    it.requestMethod = method
                    check(it.responseCode == 405 && it.getHeaderField("Allow") == "GET")
                }
                for (path in listOf("$ANDROID_CATALOG_PATH/?locale=en", "/api/v1/i18n/%61ndroid?locale=en",
                    "/api/v1/i18n/nearby", "/healthz", "/oauth2/callback")) request(path) {
                    check(it.responseCode == 404)
                }
                request("$ANDROID_CATALOG_PATH?locale=fr") { check(it.responseCode == 404) }
                for (name in listOf("Authorization", "Cookie")) request(english) {
                    it.setRequestProperty(name, "test-value")
                    check(it.responseCode == 400)
                }
                proxy.catalogPublication = FixtureCatalogPublication(17)
                fun publication(validator: String?, expected: String): String {
                    var etag: String? = null
                    request(english) {
                        if (validator != null) it.setRequestProperty("If-None-Match", validator)
                        check(it.responseCode == 200 && expected in it.inputStream.use { body -> body.readAllBytes().decodeToString() })
                        etag = it.getHeaderField("ETag")
                    }
                    return checkNotNull(etag)
                }
                val first = publication(null, "\"revision\":18")
                check(publication(null, "Fixture catalog ready") == first)
                val newer = publication(first, "\"revision\":19")
                check(publication(null, "Sign in to fixture Hibi") == newer && newer != first)
                request(english) {
                    it.setRequestProperty("If-None-Match", newer)
                    check(it.responseCode == 304 && it.inputStream.use { body -> body.read() } == -1)
                }
                request("$ANDROID_CATALOG_PATH?locale=it") {
                    check(it.responseCode == 200 && it.getHeaderField("ETag") == "\"test-it\"")
                }
                proxy.catalogPublication = null
                check(publication(newer, "\"revision\":17") == "\"test-en\"")
            }
        }
    }

    private class FakeDevice(val profile: IntegrationProfile, private val wrong: Map<String, String> = emptyMap(),
        private val failedMutation: String? = null, private val expectedShoppingCommand: List<String>? = null) : HostCommands {
        val device = IntegrationDevice(this, fakeAdb, profile)
        val reads = mutableListOf<String>()
        val mutations = mutableListOf<String>()
        val uninstalled = mutableListOf<String>()
        private val installed = mutableListOf<String>()
        private var root = false
        private var reverse = false
        private var chromeFlags: String? = null

        private fun label(command: Command): String {
            check(command.args.take(3) == listOf(fakeAdb.toString(), "-s", profile.serial))
            return when (val label = command.label.substringAfter(": ")) {
                "inspect AVD identity" -> if (command.args.last() == "get-state") "ADB state" else "AVD name"
                else -> label
            }
        }

        override fun run(command: Command) {
            val action = label(command)
            if (action == "Existing user CA directory check") return
            mutations += action
            if (action == failedMutation) throw IntegrationFailure("Controlled failure: $action")
            when (action) {
                "enable root ADB" -> root = true
                "restore non-root ADB" -> root = false
                "install fixture reverse" -> reverse = true
                "remove fixture reverse" -> reverse = false
                "install fixture Chrome command line" -> {
                    val script = command.args.last()
                    val file = checkNotNull(Regex("/data/local/tmp/chrome-command-line\\.hibi-[0-9a-f-]{36}")
                        .find(script)).value
                    check(chromeFlags == null && root && script.startsWith("set -C;") &&
                        "'hibi-fixture --enable-automation' > $file && ln -T $file /data/local/tmp/chrome-command-line" in script)
                    chromeFlags = file
                }
                "remove fixture Chrome command line" -> {
                    val script = command.args.last()
                    val file = checkNotNull(chromeFlags)
                    check(root && "[ /data/local/tmp/chrome-command-line -ef $file ]" in script &&
                        script.endsWith("rm -f $file"))
                    chromeFlags = null
                }
                "install fixture package" -> {
                    val pkg = if (installed.isEmpty()) HIBI_APP else HIBI_TEST_APP
                    check(command.args.takeLast(3) == listOf("--pkg", pkg, fakeApk.toString()))
                    installed += pkg
                }
                "uninstall fixture package" -> uninstalled += command.args.last()
                "pin fixture app language" -> check(command.args.drop(3) == listOf("shell", "cmd", "locale",
                    "set-app-locales", HIBI_APP, "--user", "current", "--locales", "en"))
            }
        }

        override fun <T> read(command: Command, limit: Int, decode: (ByteArray) -> T): T {
            val label = label(command)
            reads += label
            if (label == "Shopping contract instrumentation") check(command.args.drop(3) == expectedShoppingCommand)
            val output = wrong[label] ?: when (label) {
                "ADB state" -> "device"
                "AVD name" -> "${profile.avd}\nOK"
                "boot", "airplane mode" -> "1"
                "SDK" -> "${profile.api}"
                "build ID" -> profile.build
                "image revision" -> profile.revision
                "build type" -> "userdebug"
                "Wi-Fi" -> "0"
                "reverse list", "fixture packages" -> ""
                "check owned fixture reverse" -> if (reverse) "UsbFfs tcp:$FIXTURE_PORT tcp:$FIXTURE_PORT" else ""
                "Chrome package" -> "package:$CHROME"
                "Chrome command line" -> if (chromeFlags != null) "present" else "absent"
                "ADB user" -> if (root) "0" else "2000"
                "check owned fixture package" -> installed.filter { it.startsWith(command.args.last()) }.joinToString("\n") { "package:$it" }
                "clear fixture app data" -> { mutations += label; "Success" }
                else -> error("Unexpected fake ADB query: $label")
            }
            return decode(output.encodeToByteArray())
        }

        override fun start(command: Command): Process = error("The fake must not start a process")
    }
}
