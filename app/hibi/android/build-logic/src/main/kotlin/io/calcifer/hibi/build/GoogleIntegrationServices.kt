package io.calcifer.hibi.build

import java.math.BigInteger
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.time.Instant
import java.util.Base64

private const val GOOGLE_FIXTURE_DATABASE = "hibi_google_fixture"
private const val GOOGLE_FIXTURE_AUDIENCE = "123456789-fixture-server.apps.googleusercontent.com"
private const val GOOGLE_FIXTURE_PRESENTER = "123456789-fixture-android.apps.googleusercontent.com"
private const val GOOGLE_FIXTURE_KEY_ID = "hibi-android-fixture"
private const val ASSERTION_SECONDS = 60

internal data class GoogleFixtureBinaries(val api: Path, val catalogDirectory: Path, val shoppingPacker: Path)

internal fun prepareGoogleIntegrationHost(host: HostCommands, root: Path): GoogleFixtureBinaries {
    preflightFixtureHost(host, browserIssuer = false)
    val backend = root.resolve("app/hibi/backend")
    // Do not replace the binary built without this feature for the browser fixture.
    val api = buildFixtureBinary(host, backend, "hibi-backend", "Google fixture Rust API",
        target = backend.resolve("target/android-google-fixture"), extraArgs = listOf("--features", "android-test-fixture"))
    return GoogleFixtureBinaries(api, root.resolve("app/hibi/localization"), backend.resolve("pack-shopping-catalog.py"))
}

private enum class GoogleFixtureIdentity(val wireName: String, val admitted: Boolean) {
    MEMBER("member", true), NONMEMBER("nonmember", false), CREATOR("creator", true), RECIPIENT("recipient", true),
    DELETER("deleter", true), SURVIVOR("survivor", true);

    val subject get() = "hibi-google-fixture-$wireName"
}

private val admittedSubjects = GoogleFixtureIdentity.entries.filter { it.admitted }.map { "'${it.subject}'" }

private class GoogleFixtureSigner {
    private val key = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val base64 = Base64.getUrlEncoder().withoutPadding()
    private val header = encode("""{"alg":"RS256","typ":"JWT","kid":"$GOOGLE_FIXTURE_KEY_ID"}""")

    private fun encode(text: String) = base64.encodeToString(text.encodeToByteArray())

    private fun encodeUnsigned(value: BigInteger) = base64.encodeToString(value.toByteArray().let {
        if (it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it
    })

    fun jwks(): String {
        val publicKey = key.public as RSAPublicKey
        val n = encodeUnsigned(publicKey.modulus)
        val e = encodeUnsigned(publicKey.publicExponent)
        return """{"keys":[{"kty":"RSA","alg":"RS256","use":"sig","kid":"$GOOGLE_FIXTURE_KEY_ID","n":"$n","e":"$e"}]}"""
    }

    fun assertion(body: ByteArray): ByteArray? {
        val fields = request.matchEntire(body.decodeToString())?.groupValues ?: return null
        val (firstKey, firstValue, secondKey, secondValue) = fields.drop(1)
        if (firstKey == secondKey) return null
        val (nonce, name) = if (firstKey == "nonce") firstValue to secondValue else secondValue to firstValue
        if (!canonicalNonce.matches(nonce)) return null
        val identity = GoogleFixtureIdentity.entries.firstOrNull { it.wireName == name } ?: return null

        val now = Instant.now().epochSecond
        // Only allowlisted subjects and canonical hex can reach the payload. No emails, profile data or user-supplied claims.
        val claims = """{"iss":"https://accounts.google.com","aud":"$GOOGLE_FIXTURE_AUDIENCE","azp":"$GOOGLE_FIXTURE_PRESENTER","sub":"${identity.subject}","iat":$now,"exp":${now + ASSERTION_SECONDS},"nonce":"$nonce"}"""
        val signed = "$header.${encode(claims)}"
        val signature = Signature.getInstance("SHA256withRSA").apply {
            initSign(key.private)
            update(signed.encodeToByteArray())
        }.sign()
        return """{"id_token":"$signed.${base64.encodeToString(signature)}"}""".encodeToByteArray()
    }

    private companion object {
        private const val WS = "[ \\t\\r\\n]*"
        // This small fixture protocol accepts exactly two unescaped string fields, in either order.
        private val request = Regex("""$WS\{$WS"(nonce|identity)"$WS:$WS"([a-z0-9]{1,64})"$WS,$WS"(nonce|identity)"$WS:$WS"([a-z0-9]{1,64})"$WS\}$WS""")
        private val canonicalNonce = Regex("[0-9a-f]{64}")
    }
}

internal class GoogleFixtureSession(
    val tls: FixtureTlsFiles,
    val observations: Observations,
    private val docker: LocalDocker,
    private val postgresContainer: String,
    private val catalogDirectory: Path,
) {
    fun refreshStatuses(): List<Int> = postStatuses(ApiRoute.SESSION_REFRESH)
    fun signInStatuses(): List<Int> = postStatuses(ApiRoute.GOOGLE_SESSION)
    fun deletionStatuses(): List<Int> = observations.since(0).filterIsInstance<ApiCall>()
        .filter { it.method == FixtureMethod.DELETE && it.route == ApiRoute.ACCOUNT }.map { it.status }

    fun readmitDeletedIdentity() = docker.postgresSql(postgresContainer, GOOGLE_FIXTURE_DATABASE, "Re-admit disposable Google identity", """
        INSERT INTO hibi_google_admissions (subject) VALUES ('${GoogleFixtureIdentity.DELETER.subject}');
    """.trimIndent())

    private fun postStatuses(route: ApiRoute) = observations.since(0).filterIsInstance<ApiCall>()
        .filter { it.method == FixtureMethod.POST && it.route == route }.map { it.status }

    fun verifyPublishedCatalogs(): Long = safeStep("Verify real Rust catalogs over fixture TLS") {
        verifyFixtureCatalogs(tls.tls, catalogDirectory)
    }

    fun expireAccess() = docker.postgresSql(postgresContainer, GOOGLE_FIXTURE_DATABASE, "Expire disposable Google access", """
        UPDATE hibi_sessions SET access_expires_at = statement_timestamp()
        WHERE current_database() = '$GOOGLE_FIXTURE_DATABASE' AND access_expires_at > statement_timestamp()
          AND subject IN (${admittedSubjects.joinToString()});
    """.trimIndent())
}

internal fun startGoogleFixture(host: HostCommands, binaries: GoogleFixtureBinaries, owned: OwnedResources): GoogleFixtureSession {
    val directory = prepareFixtureRuntime(owned)
    val tls = generateFixtureTls(host, directory, browserIssuer = false)
    val docker = LocalDocker(host)
    val postgres = startFixturePostgres(docker, directory, owned, GOOGLE_FIXTURE_DATABASE)
    docker.postgresSql(postgres.container, GOOGLE_FIXTURE_DATABASE, "Create disposable deletion journal database",
        "CREATE DATABASE hibi_google_fixture_journal;")
    val shoppingPackage = packFixtureShoppingCatalog(host, binaries.shoppingPacker, directory)
    val signer = safeStep("Create ephemeral Google fixture signing key") { GoogleFixtureSigner() }
    val jwks = directory.resolve("google-jwks.json")
    safeStep("Write Google fixture public JWKS") { privateText(jwks, signer.jwks()) }

    val apiPort = safeStep("Select loopback API port") { generateSequence(::unusedPort).first { it != FIXTURE_PORT } }
    val observations = Observations()
    val proxy = safeStep("Bind local fixture TLS on port $FIXTURE_PORT") {
        FixtureProxy(tls.tls, issuer = null, api = apiPort, observations = observations, googleAssertion = signer::assertion)
    }
    owned.own("stop fixture TLS proxy", proxy::close)
    val api = host.start(Command("Start local Google fixture Rust API", listOf(binaries.api.toString()), directory = directory,
        environment = mapOf("HIBI_AUTH_MODE" to "google-fixture", "HIBI_GOOGLE_FIXTURE_JWKS_FILE" to jwks.toString(),
            "HIBI_GOOGLE_FIXTURE_DELETION" to "1", "HIBI_DELETION_JOURNAL_MODE" to "unmanaged",
            "HIBI_PORT" to "$apiPort", "HIBI_BIND_ADDR" to "127.0.0.1", "HIBI_DATABASE_URL" to postgres.url(),
            "HIBI_CATALOG_IMAGE_DIR" to shoppingPackage.toString())))
    owned.own("stop local Google fixture Rust API") { LocalCommands.stop(api) }
    // The protected endpoint is reachable only after the Rust API has migrated this database.
    awaitReady("Local Google fixture Rust API over validated TLS", 20_000, processAlive = api::isAlive) { remaining ->
        apiReady(tls.tls, (remaining / 2).coerceIn(1, 750).toInt())
    }
    docker.postgresSql(postgres.container, GOOGLE_FIXTURE_DATABASE, "Admit disposable Google identities", """
        INSERT INTO hibi_google_admissions (subject) VALUES ${admittedSubjects.joinToString { "($it)" }};
    """.trimIndent())
    return GoogleFixtureSession(tls, observations, docker, postgres.container, binaries.catalogDirectory)
}
