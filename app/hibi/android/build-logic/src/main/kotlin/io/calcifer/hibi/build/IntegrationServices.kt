package io.calcifer.hibi.build

import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import java.util.logging.Level
import java.util.logging.Logger
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import kotlin.io.path.isExecutable
import kotlin.io.path.isRegularFile

private const val REDIS_IMAGE = "redis@sha256:5af80107c1eeecb484a2269b80a26d12bfa6521787da4663bd9f19f60a163483"
private const val POSTGRES_IMAGE = "postgres:16.8@sha256:301bcb60b8a3ee4ab7e147932723e3abd1cef53516ce5210b39fd9fe5e3602ae"
private const val REDIS_NAMESPACE = "hibi-android-fixture"
private const val GENERATION_KEY = "$REDIS_NAMESPACE:control:generation"
private const val FIXTURE_CALLBACK = "io.calcifer.hibi.fixture:/oauth2/callback"
internal const val ACCESS_SECONDS = 15
private val random = SecureRandom()

internal fun jsonString(value: String) = buildString {
    append('"')
    for (character in value) when (character) {
        '\\', '"' -> append('\\').append(character)
        in '\u0000'..'\u001f' -> append("\\u").append(character.code.toString(16).padStart(4, '0'))
        else -> append(character)
    }
    append('"')
}

private fun secret(bytes: Int) = HexFormat.of().formatHex(ByteArray(bytes).apply(random::nextBytes))

internal fun privateText(file: Path, text: String) {
    Files.createFile(file, PRIVATE_FILE)
    Files.writeString(file, text)
}

internal data class FixtureTlsFiles(val ca: Path, val caName: String, val tls: SSLContext)

internal fun generateFixtureTls(host: HostCommands, directory: Path, browserIssuer: Boolean = true): FixtureTlsFiles = safeStep("Create fixture TLS") {
    fun openssl(vararg args: String) = Command("Generate fixture TLS material", listOf("openssl", *args), directory = directory)
    host.run(openssl("req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1", "-sha256",
        "-subj", "/CN=Hibi disposable AVD fixture CA", "-keyout", "ca.key", "-out", "ca.pem",
        "-addext", "basicConstraints=critical,CA:TRUE", "-addext", "keyUsage=critical,keyCertSign,cRLSign"))
    host.run(openssl("req", "-new", "-newkey", "rsa:2048", "-nodes", "-subj", "/CN=localhost",
        "-keyout", "tls.key", "-out", "tls.csr"))
    privateText(directory.resolve("tls.ext"), "subjectAltName=DNS:localhost\nextendedKeyUsage=serverAuth\n")
    host.run(openssl("x509", "-req", "-in", "tls.csr", "-CA", "ca.pem", "-CAkey", "ca.key", "-CAcreateserial",
        "-out", "tls.pem", "-days", "1", "-sha256", "-extfile", "tls.ext"))
    val keyFiles = mutableListOf("ca.key", "tls.key")
    if (browserIssuer) {
        host.run(openssl("genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048", "-out", "issuer.key"))
        keyFiles += "issuer.key"
    }
    for (key in keyFiles) {
        Files.setPosixFilePermissions(directory.resolve(key), PosixFilePermissions.fromString("rw-------"))
    }
    val caName = host.read(openssl("x509", "-in", "ca.pem", "-subject_hash_old", "-noout"), 32) {
        val hash = it.decodeToString().trim()
        requireIntegration(hash.matches(Regex("[a-f0-9]{8}")), "Unexpected fixture CA hash")
        "$hash.0"
    }
    val ca = directory.resolve("ca.pem")
    // After signing, retain only the files still needed by the selected AVD and the Rust services.
    val tls = fixtureTls(certificate(ca), certificate(directory.resolve("tls.pem")), privateKey(directory.resolve("tls.key")))
    for (file in listOf("ca.key", "ca.srl", "tls.csr", "tls.ext", "tls.key", "tls.pem")) Files.delete(directory.resolve(file))
    FixtureTlsFiles(ca, caName, tls)
}

private fun certificate(file: Path) = Files.newInputStream(file).use {
    CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
}

private fun privateKey(file: Path): PrivateKey {
    val pem = Files.readAllLines(file).filterNot { it.startsWith("-----") }.joinToString("")
    val keyBytes = Base64.getDecoder().decode(pem)
    return try { KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyBytes)) }
    finally { keyBytes.fill(0) }
}

internal fun unusedPort() = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }

internal class RedisFixture(private val port: Int, private val password: String) {
    fun invalidateGeneration() = requireIntegration(integer(1_000, "INCR", GENERATION_KEY) >= 2,
        "Expected a live issuer generation before rejecting renewal")

    fun ready(timeoutMs: Int) = try {
        integer(timeoutMs, "EXISTS", GENERATION_KEY) in 0..1
    } catch (_: IOException) {
        false
    }

    private fun integer(timeoutMs: Int, vararg arguments: String): Int = Socket().use { connection ->
        connection.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
        connection.soTimeout = timeoutMs
        val output = connection.getOutputStream().buffered()
        val input = connection.getInputStream().buffered()
        fun send(vararg fields: String) {
            output.write("*${fields.size}\r\n".encodeToByteArray())
            for (field in fields) {
                val bytes = field.encodeToByteArray()
                try {
                    output.write("\$${bytes.size}\r\n".encodeToByteArray())
                    output.write(bytes)
                    output.write("\r\n".encodeToByteArray())
                } finally { bytes.fill(0) }
            }
            output.flush()
        }
        fun reply(): String {
            val line = StringBuilder()
            repeat(128) {
                val next = input.read()
                if (next < 0) throw EOFException("Redis fixture closed before replying")
                if (next == '\r'.code) {
                    val terminator = input.read()
                    if (terminator < 0) throw EOFException("Redis fixture closed mid-reply")
                    if (terminator == '\n'.code) return line.toString()
                }
                if (next !in 32..126) throw IntegrationFailure("Invalid Redis fixture reply")
                line.append(next.toChar())
            }
            throw IntegrationFailure("Redis fixture reply exceeded the limit")
        }
        // Authenticate directly through RESP over the loopback socket; no redis-cli argument/env.
        send("AUTH", "hibi-fixture", password)
        requireIntegration(reply() == "+OK", "Redis fixture authentication failed")
        send(*arguments)
        val response = reply()
        val value = response.takeIf { it.matches(Regex(":[0-9]+")) }?.drop(1)?.toIntOrNull()
        value ?: throw IntegrationFailure("Expected an integer Redis fixture reply")
    }
}

internal class LocalDocker(private val host: HostCommands) {
    private fun command(label: String, vararg args: String, timeoutMs: Long = 15_000) =
        Command(label, listOf("docker", "--host", "unix:///var/run/docker.sock", *args), timeoutMs)

    fun preflight(browserIssuer: Boolean = true) {
        host.run(command("Local Docker socket check", "info", "--format", "{{.ServerVersion}}"))
        host.run(command("Required cached PostgreSQL image check", "image", "inspect", POSTGRES_IMAGE))
        if (browserIssuer) host.run(command("Required cached Redis image check", "image", "inspect", REDIS_IMAGE))
    }

    fun create(owned: OwnedResources, label: String, vararg args: String): String {
        val run = UUID.randomUUID().toString()
        val name = "hibi-integration-${label.lowercase()}-$run"
        val owner = "io.calcifer.hibi.integration=$run"
        owned.own("remove disposable $label container") {
            val id = host.read(command("Find owned $label container", "container", "ls", "--all", "--quiet", "--no-trunc",
                "--filter", "label=$owner", "--filter", "name=^/$name\$"), 256) { output ->
                output.decodeToString().trim().also {
                    requireIntegration(it.isEmpty() || it.matches(Regex("[a-f0-9]{64}")), "Unexpected owned container ID")
                }
            }
            if (id.isNotEmpty()) host.run(command("Remove disposable $label container", "rm", "--force", "--volumes", id))
        }
        host.run(command("Create disposable $label container", "create", "--pull=never", "--log-driver=none",
            "--name", name, "--label", owner, *args))
        host.run(command("Start disposable $label container", "start", name))
        return name
    }

    fun port(container: String, label: String, internalPort: Int) =
        host.read(command("Check disposable $label port", "port", container, "$internalPort/tcp"), 128) { output ->
            val port = Regex("127\\.0\\.0\\.1:([0-9]+)").matchEntire(output.decodeToString().trim())
                ?.groupValues?.get(1)?.toIntOrNull()
            port?.takeIf { it in 1..65535 } ?: throw IntegrationFailure("Disposable $label is not bound only to loopback")
        }

    fun postgresReady(container: String, timeoutMs: Long): Boolean = try {
        host.run(command("PostgreSQL readiness probe", "exec", container, "pg_isready", "--quiet", "--host", "127.0.0.1",
            "--timeout", "1", timeoutMs = timeoutMs))
        true
    } catch (_: IntegrationFailure) {
        false
    }

    fun postgresSql(container: String, database: String, label: String, sql: String) =
        host.run(command(label, "exec", "--interactive", container, "psql", "--no-psqlrc", "--quiet",
            "--set=ON_ERROR_STOP=1", "--host=/var/run/postgresql", "--username=postgres", "--dbname=$database")
            .copy(input = sql.encodeToByteArray()))
}

internal data class RustBinaries(val issuer: Path, val api: Path, val catalogDirectory: Path, val shoppingPacker: Path)

internal fun preflightFixtureHost(host: HostCommands, browserIssuer: Boolean) {
    LocalDocker(host).preflight(browserIssuer)
    host.run(Command("OpenSSL tool check", listOf("openssl", "version")))
    if (browserIssuer) host.run(Command("htpasswd bcrypt check", listOf("htpasswd", "-nBiC", "6", "fixture-probe"),
        input = "local-tool-probe\n".encodeToByteArray()))
}

internal fun buildFixtureBinary(host: HostCommands, dir: Path, binary: String, label: String,
    target: Path = dir.resolve("target"), extraArgs: List<String> = emptyList()): Path {
    requireIntegration(dir.resolve("Cargo.toml").isRegularFile(), "Missing $label crate")
    host.run(Command("Build local $label offline with Cargo", listOf("cargo", "build", "--locked", "--offline", "--target-dir",
        target.toString()) + extraArgs, timeoutMs = 240_000, directory = dir))
    return target.resolve("debug/$binary").also {
        requireIntegration(it.isRegularFile() && it.isExecutable(), "Missing locally built $label binary")
    }
}

internal fun prepareIntegrationHost(host: HostCommands, root: Path): RustBinaries {
    preflightFixtureHost(host, browserIssuer = true)
    return RustBinaries(buildFixtureBinary(host, root.resolve("app/authorization-server"), "calcifer-authorization-server", "Rust issuer"),
        buildFixtureBinary(host, root.resolve("app/hibi/backend"), "hibi-backend", "Rust API"), root.resolve("app/hibi/localization"),
        root.resolve("app/hibi/backend/pack-shopping-catalog.py"))
}

internal enum class Login(val username: String, val group: String = "hibi-users") {
    MEMBER("member"), CREATOR("creator"), RECIPIENT("recipient"), NONMEMBER("nonmember", "other-users");
    val hashRef get() = "HIBI_${name}_HASH"
}

internal class FixtureSession(
    val tls: FixtureTlsFiles,
    val redis: RedisFixture,
    val observations: Observations,
    private val inputs: Map<Login, String>,
    private val proxy: FixtureProxy,
    private val catalogDirectory: Path,
) {
    fun stage(device: IntegrationDevice, vararg logins: Login) =
        device.stageLogins(logins.map { it.username to inputs.getValue(it) })

    fun verifyPublishedCatalogs(): Long = safeStep("Verify real Rust catalogs over fixture TLS") {
        verifyFixtureCatalogs(tls.tls, catalogDirectory)
    }

    fun checkWithCatalogPublication(revision: Long, check: () -> Unit) {
        proxy.catalogPublication = FixtureCatalogPublication(revision)
        try { check() } finally { proxy.catalogPublication = null }
    }
}

internal fun verifyFixtureCatalogs(tls: SSLContext, directory: Path, origin: String = FIXTURE_ORIGIN): Long {
    val revisions = mutableSetOf<Long>()
    val etags = mutableSetOf<String>()
    for (locale in listOf("it", "en")) {
        val expected = Files.newInputStream(directory.resolve("$locale.json")).use { it.readNBytes(65_537) }
        requireIntegration(expected.size in 1..65_536, "Unexpected bundled $locale catalog size")
        val revision = Regex("\"revision\"\\s*:\\s*([1-9][0-9]*)").find(expected.decodeToString())
            ?.groupValues?.get(1)?.toLongOrNull()
        requireIntegration(revision != null && revision <= Long.MAX_VALUE - 2, "Invalid bundled $locale catalog revision")
        revisions += checkNotNull(revision)
        fun request(validator: String?, check: (HttpsURLConnection) -> Unit) {
            val connection = URI.create("$origin$ANDROID_CATALOG_PATH?locale=$locale").toURL()
                .openConnection(Proxy.NO_PROXY) as HttpsURLConnection
            try {
                connection.sslSocketFactory = tls.socketFactory
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connectTimeout = 2_000
                connection.readTimeout = 5_000
                if (validator != null) connection.setRequestProperty("If-None-Match", validator)
                check(connection)
            } finally { connection.disconnect() }
        }
        lateinit var etag: String
        request(null) { connection ->
            requireIntegration(connection.responseCode == 200 && connection.getHeaderField("Content-Language") == locale &&
                connection.contentType == "application/json" && connection.getHeaderField("Cache-Control") == "public, no-cache",
                "Unexpected unauthenticated $locale catalog response")
            requireIntegration(connection.inputStream.use { it.readNBytes(expected.size + 1) }.contentEquals(expected),
                "Rust $locale catalog differs from the checked-in document")
            val tag = connection.getHeaderField("ETag")
            requireIntegration(tag != null && Regex("\"[!#-~]+\"").matches(tag) && etags.add(tag),
                "Missing or reused $locale catalog validator")
            etag = checkNotNull(tag)
        }
        request(etag) { connection ->
            requireIntegration(connection.responseCode == 304 && connection.getHeaderField("ETag") == etag &&
                connection.inputStream.use { it.read() } == -1, "Expected bodyless $locale catalog revalidation")
        }
    }
    requireIntegration(revisions.size == 1, "Catalog publication revisions differ by locale")
    return revisions.single()
}

internal fun prepareFixtureRuntime(owned: OwnedResources): Path {
    val directory = safeStep("Create restricted fixture directory") { Files.createTempDirectory("hibi-integration.", PRIVATE_DIR) }
    owned.own("remove temporary fixture files") {
        Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
    }
    requireIntegration(System.getProperty("javax.net.debug").isNullOrEmpty(), "Disable TLS debug logging for Hibi integration")
    requireIntegration(java.net.CookieHandler.getDefault() == null,
        "Hibi integration requires that the Gradle JVM does not retain global HTTP cookies")
    // JDK HTTP traces can otherwise include URLs, cookies and authorization headers.
    for (name in listOf("com.sun.net.httpserver", "sun.net.www.protocol.http.HttpURLConnection", "sun.net.www.http.HttpClient",
        "sun.net.www.protocol.https.HttpsURLConnectionImpl")) {
        val logger = Logger.getLogger(name)
        val old = logger.level
        logger.level = Level.OFF
        owned.own("restore HTTP logging level") { logger.level = old }
    }
    return directory
}

internal class FixturePostgres(val container: String, private val port: Int, private val password: String,
    private val database: String) {
    fun url() = "postgresql://postgres:$password@127.0.0.1:$port/$database"
}

internal fun startFixturePostgres(docker: LocalDocker, directory: Path, owned: OwnedResources,
    database: String = "postgres"): FixturePostgres {
    val password = secret(24)
    val passwordFile = directory.resolve("postgres-password")
    safeStep("Write restricted PostgreSQL configuration") { privateText(passwordFile, "$password\n") }
    val container = docker.create(owned, "PostgreSQL", "--platform", "linux/amd64", "--publish", "127.0.0.1::5432",
        "--tmpfs", "/var/lib/postgresql/data", "--env", "POSTGRES_PASSWORD_FILE=/run/hibi-postgres-password",
        "--env", "POSTGRES_DB=$database", "--mount",
        "type=bind,source=$passwordFile,target=/run/hibi-postgres-password,readonly", POSTGRES_IMAGE)
    val port = docker.port(container, "PostgreSQL", 5432)
    awaitReady("Disposable PostgreSQL", 30_000) { docker.postgresReady(container, it.coerceAtMost(3_000)) }
    return FixturePostgres(container, port, password, database)
}

internal fun packFixtureShoppingCatalog(host: HostCommands, packer: Path, directory: Path): Path {
    val output = directory.resolve("shopping-catalog")
    host.run(Command("Pack the published Shopping catalog fixture", listOf("python3", "-B", packer.toString(),
        "--output", output.toString())))
    return output
}

internal fun startFixture(host: HostCommands, binaries: RustBinaries, owned: OwnedResources): FixtureSession {
    val directory = prepareFixtureRuntime(owned)
    val tls = generateFixtureTls(host, directory)
    val docker = LocalDocker(host)
    val postgres = startFixturePostgres(docker, directory, owned)

    val redisPassword = secret(32)
    val acl = directory.resolve("redis.acl")
    safeStep("Write restricted Redis configuration") {
        privateText(acl, "user default off\nuser hibi-fixture on >$redisPassword ~* +@all\n")
    }
    val (uid, gid) = safeStep("Read fixture file ownership") {
        Files.getAttribute(acl, "unix:uid") to Files.getAttribute(acl, "unix:gid")
    }
    val redisContainer = docker.create(owned, "Redis", "--user", "$uid:$gid", "--publish", "127.0.0.1::6379",
        "--mount", "type=bind,source=$acl,target=/fixture.acl,readonly", REDIS_IMAGE, "redis-server", "--aclfile",
        "/fixture.acl", "--protected-mode", "no", "--save", "", "--appendonly", "no", "--maxmemory-policy", "noeviction")
    val redisPort = docker.port(redisContainer, "Redis", 6379)
    val redis = RedisFixture(redisPort, redisPassword)
    awaitReady("Disposable Redis", 8_000) { remaining ->
        redis.ready(remaining.coerceAtMost(500).toInt())
    }

    val loginInputs = Login.entries.associateWith { secret(18) }
    val hashes = loginInputs.map { (login, password) ->
        val bytes = "$password\n".encodeToByteArray()
        try {
            val hash = host.read(Command("Generate disposable login hash", listOf("htpasswd", "-nBiC", "6", login.username),
                input = bytes), 256) { output ->
                val text = output.decodeToString().trim()
                val value = text.substringAfter(':', "")
                requireIntegration(text.startsWith("${login.username}:") && value.matches(Regex("\\$2[aby]\\$06\\$[./A-Za-z0-9]{53}")),
                    "Unexpected disposable login hash format")
                value
            }
            login.hashRef to hash
        } finally { bytes.fill(0) }
    }.toMap()
    val users = Login.entries.joinToString(",") { login ->
        """"${login.username}":{"local-username":"${login.username}","password-hash-env":"${login.hashRef}","canonical-subject":"user:${login.username}","groups":["${login.group}"],"authentication-methods":["password"]}"""
    }
    val catalog = directory.resolve("catalog.json")
    safeStep("Write restricted issuer catalog") {
        privateText(catalog, """{"identity":{"groups":["admin","hibi-users","other-users"],"users":{$users},"clients":{"hibi":{"id":"hibi-android","audience":"hibi-api","allowed-groups":["hibi-users"],"redirect-uris":["$FIXTURE_CALLBACK"],"scopes":["openid","hibi.time.read","offline_access"],"authentication-methods":["none"],"grant-types":["authorization_code","refresh_token"],"require-proof-key":true,"access-token-ttl":"${ACCESS_SECONDS}s"}}}}""")
    }
    val issuerPort = unusedPort()
    val apiPort = generateSequence(::unusedPort).first { it != issuerPort }
    val observations = Observations()
    val proxy = safeStep("Bind local fixture TLS on port $FIXTURE_PORT") { FixtureProxy(tls.tls, issuerPort, apiPort, observations) }
    owned.own("stop fixture TLS proxy", proxy::close)
    val issuer = host.start(Command("Start local Rust issuer", listOf(binaries.issuer.toString(), "--serve-connected-preview", "$issuerPort"),
        directory = directory, environment = mapOf(
            "PATH" to "/usr/bin:/bin", "AUTH_ISSUER" to FIXTURE_ORIGIN, "AUTH_LOCAL_LOGIN_ENABLED" to "true",
            "AUTH_STATE_ENABLED" to "true", "AUTH_STATE_ROLE" to "CLOUD", "AUTH_STATE_REDIS_HOST" to "127.0.0.1",
            "AUTH_STATE_REDIS_PORT" to "$redisPort", "AUTH_STATE_REDIS_NAMESPACE" to REDIS_NAMESPACE,
            "AUTH_STATE_REDIS_USERNAME" to "hibi-fixture", "AUTH_STATE_REDIS_PASSWORD" to redisPassword,
            "AUTH_CLIENT_CATALOG" to catalog.toString(), "AUTH_SIGNING_KEY_LOCATION" to directory.resolve("issuer.key").toString(),
        ) + hashes + listOf("GOOGLE_CLIENT_ID", "GOOGLE_CLIENT_SECRET", "GRAFANA_OIDC_CLIENT_SECRET", "GRAFANA_API_CLIENT_SECRET")
            .associateWith { secret(24) }))
    owned.own("stop local Rust issuer") { LocalCommands.stop(issuer) }
    var jwks: ByteArray? = null
    awaitReady("Rust issuer JWKS over validated TLS", 12_000, processAlive = issuer::isAlive) { remaining ->
        jwks = readFixtureJwks(tls.tls, timeoutMs = (remaining / 2).coerceIn(1, 750).toInt())
        jwks != null
    }
    val jwksFile = directory.resolve("issuer-jwks.json")
    safeStep("Write validated issuer JWKS") {
        Files.createFile(jwksFile, PRIVATE_FILE)
        Files.write(jwksFile, checkNotNull(jwks))
    }
    val shoppingPackage = packFixtureShoppingCatalog(host, binaries.shoppingPacker, directory)
    val api = host.start(Command("Start local Rust API", listOf(binaries.api.toString()), directory = directory,
        environment = mapOf("HIBI_ISSUER" to FIXTURE_ORIGIN, "HIBI_JWKS_FILE" to jwksFile.toString(), "HIBI_PORT" to "$apiPort",
            "HIBI_CATALOG_IMAGE_DIR" to shoppingPackage.toString(), "HIBI_BIND_ADDR" to "127.0.0.1",
            "HIBI_DATABASE_URL" to postgres.url(), "HIBI_DELETION_JOURNAL_MODE" to "unmanaged")))
    owned.own("stop local Rust API") { LocalCommands.stop(api) }
    // The real API binds only after connecting to the database and applying its schema. Probe
    // through TLS and routing too; an unauthenticated request must be rejected by its auth layer.
    awaitReady("Local Rust API over validated TLS", 20_000, processAlive = api::isAlive) { remaining ->
        apiReady(tls.tls, (remaining / 2).coerceIn(1, 750).toInt())
    }
    return FixtureSession(tls, redis, observations, loginInputs, proxy, binaries.catalogDirectory)
}

internal fun apiReady(tls: SSLContext, timeoutMs: Int): Boolean {
    val connection = java.net.URI.create("$FIXTURE_ORIGIN/api/v1/spaces").toURL()
        .openConnection(java.net.Proxy.NO_PROXY) as javax.net.ssl.HttpsURLConnection
    try {
        connection.sslSocketFactory = tls.socketFactory
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = timeoutMs
        connection.readTimeout = timeoutMs
        return connection.responseCode == 401
    } catch (_: IOException) {
        return false
    } finally { connection.disconnect() }
}
