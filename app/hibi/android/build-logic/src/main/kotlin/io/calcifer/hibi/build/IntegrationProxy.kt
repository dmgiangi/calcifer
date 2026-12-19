package io.calcifer.hibi.build

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.Certificate
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

internal const val ANDROID_CATALOG_PATH = "/api/v1/i18n/android"

internal enum class ApiRoute(val label: String, path: String) {
    ANDROID_CATALOG("android_catalog", ANDROID_CATALOG_PATH),
    SHOPPING_CATALOG_MANIFEST("shopping_catalog_manifest", "/api/v1/shopping/catalog/manifest"),
    SHOPPING_CATALOG_OBJECT("shopping_catalog_object", "/api/v1/shopping/catalog/files/{sha256}"),
    GOOGLE_ASSERTION("google_fixture_assertion", "/__hibi_fixture/google/assertion"),
    GOOGLE_CHALLENGE("google_challenge", "/api/v1/auth/google/challenge"),
    GOOGLE_SESSION("google_session", "/api/v1/auth/google/session"),
    SESSION_REFRESH("session_refresh", "/api/v1/auth/session/refresh"),
    SESSION_REVOKE("session_revoke", "/api/v1/auth/session/revoke"),
    ACCOUNT("account", "/api/v1/account"),
    SPACES("spaces", "/api/v1/spaces"),
    DETAIL("detail", "/api/v1/spaces/{id}"),
    LEAVE("leave", "/api/v1/spaces/{id}/leave"),
    INVITATIONS("invitations", "/api/v1/spaces/{id}/invitations"),
    REVOKE("revoke", "/api/v1/spaces/{id}/invitations/{id}"),
    ACCEPT("accept", "/api/v1/invitations/accept"),
    SHOPPING_CARTS("shopping_carts", "/api/v1/spaces/{id}/shopping/carts"),
    SHOPPING_CART("shopping_cart", "/api/v1/spaces/{id}/shopping/carts/{id}"),
    SHOPPING_ITEMS("shopping_items", "/api/v1/spaces/{id}/shopping/carts/{id}/items"),
    SHOPPING_ITEM("shopping_item", "/api/v1/spaces/{id}/shopping/carts/{id}/items/{id}");

    val publicCatalog get() = this == ANDROID_CATALOG || this == SHOPPING_CATALOG_MANIFEST || this == SHOPPING_CATALOG_OBJECT
    private val pattern = Regex(path.replace("{id}", "[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        .replace("{sha256}", "[0-9a-f]{64}"))
    companion object {
        fun match(path: String) = entries.firstOrNull { it.pattern.matches(path) }
    }
}

internal enum class FixtureMethod { GET, POST, DELETE }
internal enum class TokenGrant { CODE, REFRESH, OTHER }
internal sealed interface ServiceEvent
internal data class ApiCall(val method: FixtureMethod, val route: ApiRoute, val status: Int) : ServiceEvent
internal data class Authorization(val method: FixtureMethod, val status: Int, val consentShown: Boolean) : ServiceEvent
internal data class TokenCall(val grant: TokenGrant, val status: Int) : ServiceEvent

internal class Observations {
    private val events = mutableListOf<ServiceEvent>()

    @Synchronized fun mark() = events.size
    @Synchronized fun since(mark: Int): List<ServiceEvent> {
        requireIntegration(events.size < LIMIT, "Service observations exceeded the fixture limit")
        return events.subList(mark, events.size).toList()
    }
    @Synchronized fun record(event: ServiceEvent) {
        if (events.size < LIMIT) events += event
    }

    private companion object { const val LIMIT = 2_000 }
}

internal const val JWKS_PATH = "/oauth2/jwks"
private const val GOOGLE_ASSERTION_PATH = "/__hibi_fixture/google/assertion"
private const val GOOGLE_ASSERTION_LIMIT = 512
private const val REQUEST_LIMIT = 16_384
private const val RESPONSE_LIMIT = 262_144
private val hopHeaders = setOf("connection", "content-length", "transfer-encoding", "keep-alive", "te",
    "trailer", "upgrade", "proxy-authorization", "proxy-authenticate", "host", "expect")

internal fun fixtureTls(ca: Certificate, server: Certificate? = null, key: PrivateKey? = null): SSLContext {
    val trust = KeyStore.getInstance("PKCS12").apply {
        load(null, null)
        setCertificateEntry("fixture-ca", ca)
    }
    val trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
    val keyManagers = if (server != null && key != null) {
        val storeSecret = CharArray(0) // in-memory only
        val store = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("fixture-tls", key, storeSecret, arrayOf(server, ca))
        }
        KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, storeSecret) }.keyManagers
    } else null
    return SSLContext.getInstance("TLS").apply { init(keyManagers, trustManagers.trustManagers, null) }
}

/** Test-only publication, enabled after both real backend representations have been checked. */
internal class FixtureCatalogPublication(baseRevision: Long) {
    internal class Representation(revision: Long, key: String, text: String) {
        val etag = "\"hibi-fixture-$revision\""
        val body = """{"locale":"en","schemaVersion":1,"revision":$revision,"messages":{${jsonString(key)}:${jsonString(text)}}}"""
            .encodeToByteArray()
    }

    // The first download leaves the Sign in label unchanged. Its visible hint confirms
    // the initial check finished before the test backgrounds the Activity.
    private val first = Representation(baseRevision + 1, "auth.browser_hint", "Fixture catalog ready")
    private val newer = Representation(baseRevision + 2, "auth.sign_in", "Sign in to fixture Hibi")
    private var published = first

    @Synchronized fun select(validator: String?): Representation {
        // The first foreground revalidation with the installed validator advances the
        // publication. If Android never sends it, the new wording won't appear.
        if (validator == first.etag) published = newer
        return published
    }
}

internal class FixtureProxy(
    tls: SSLContext,
    private val issuer: Int?,
    private val api: Int,
    private val observations: Observations,
    port: Int = FIXTURE_PORT,
    private val googleAssertion: ((ByteArray) -> ByteArray?)? = null,
) : AutoCloseable {
    private val server = HttpsServer.create(InetSocketAddress("127.0.0.1", port), 32)
    private val threads = ThreadPoolExecutor(4, 8, 15, TimeUnit.SECONDS, ArrayBlockingQueue(32), { task ->
        Thread(task, "hibi-fixture-proxy").apply { isDaemon = true }
    })
    val localPort: Int get() = server.address.port
    @Volatile var catalogPublication: FixtureCatalogPublication? = null

    init {
        try {
            server.httpsConfigurator = object : HttpsConfigurator(tls) {
                override fun configure(parameters: com.sun.net.httpserver.HttpsParameters) {
                    parameters.setSSLParameters(tls.defaultSSLParameters.apply { protocols = arrayOf("TLSv1.3", "TLSv1.2") })
                }
            }
            server.executor = threads
            server.createContext("/", ::forward)
            server.start()
        } catch (error: Exception) {
            close()
            throw error
        }
    }

    private fun forward(exchange: HttpExchange) {
        try {
            val method = FixtureMethod.entries.firstOrNull { it.name == exchange.requestMethod }
            val uri = exchange.requestURI
            val path = uri.rawPath ?: return exchange.sendResponseHeaders(400, -1)
            if (uri.isAbsolute || !path.startsWith("/") || path.startsWith("//")) return exchange.sendResponseHeaders(400, -1)
            if (path == GOOGLE_ASSERTION_PATH) {
                serveGoogleAssertion(exchange, method)
                if (method != null && exchange.responseCode >= 0) {
                    observations.record(ApiCall(method, ApiRoute.GOOGLE_ASSERTION, exchange.responseCode))
                }
                return
            }
            val route = ApiRoute.match(path)
            if (route?.publicCatalog == true && method != FixtureMethod.GET) {
                exchange.responseHeaders.set("Allow", "GET")
                return exchange.sendResponseHeaders(405, -1)
            }
            if (method == null) return exchange.sendResponseHeaders(405, -1)
            val body = exchange.requestBody.readNBytes(REQUEST_LIMIT + 1)
            if (body.size > REQUEST_LIMIT) return exchange.sendResponseHeaders(413, -1)
            if (method == FixtureMethod.GET && body.isNotEmpty()) return exchange.sendResponseHeaders(400, -1)
            if (route?.publicCatalog == true) {
                // Refuse, rather than silently strip, accidental session credentials from
                // a fixture request so the integration test detects an auth/transport regression.
                if (listOf("Authorization", "Cookie", "Cookie2").any(exchange.requestHeaders::containsKey)) {
                    observations.record(ApiCall(method, route, 400))
                    return exchange.sendResponseHeaders(400, -1)
                }
                if (route == ApiRoute.ANDROID_CATALOG && uri.rawQuery == "locale=en") {
                    catalogPublication?.let { return serveCatalog(exchange, it) }
                }
            }
            val target = if (route != null) api else issuer ?: return exchange.sendResponseHeaders(404, -1)
            // Follow no redirects. Chrome must see original redirects and cookies from the real issuer.
            val connection = URI.create("http://127.0.0.1:$target$uri").toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connectTimeout = 2_000
                connection.readTimeout = 5_000
                connection.requestMethod = method.name
                val skipRequest = hopHeaders + connectionHeaders(exchange.requestHeaders["Connection"].orEmpty())
                exchange.requestHeaders.forEach { (name, values) ->
                    if (name.lowercase() !in skipRequest) values.forEach { connection.addRequestProperty(name, it) }
                }
                if (body.isNotEmpty() || method == FixtureMethod.POST) {
                    connection.doOutput = true
                    connection.setFixedLengthStreamingMode(body.size)
                    connection.outputStream.use { it.write(body) }
                }
                val status = connection.responseCode
                val response = (if (status < 400) connection.inputStream else connection.errorStream)
                    ?.use { it.readNBytes(RESPONSE_LIMIT + 1) } ?: ByteArray(0)
                if (response.size > RESPONSE_LIMIT) return exchange.sendResponseHeaders(502, -1)
                record(method, route, path, status, body, response)
                val fields = connection.headerFields
                val skipResponse = hopHeaders + connectionHeaders(fields.entries
                    .filter { it.key.equals("connection", ignoreCase = true) }.flatMap { it.value })
                fields.forEach { (name, values) ->
                    if (name != null && name.lowercase() !in skipResponse) {
                        values.asReversed().forEach { exchange.responseHeaders.add(name, it) }
                    }
                }
                exchange.sendResponseHeaders(status, if (response.isEmpty() || status == 204 || status == 304) -1 else response.size.toLong())
                if (response.isNotEmpty() && status != 204 && status != 304) exchange.responseBody.write(response)
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            // URLs, headers and exception messages may contain credentials. Keep them out of logs.
            if (exchange.responseCode < 0) try { exchange.sendResponseHeaders(502, -1) } catch (_: IOException) { }
        } finally {
            exchange.close()
        }
    }

    private fun serveGoogleAssertion(exchange: HttpExchange, method: FixtureMethod?) {
        val assertion = googleAssertion ?: return exchange.sendResponseHeaders(404, -1)
        exchange.responseHeaders.set("Cache-Control", "no-store")
        if (method != FixtureMethod.POST) {
            exchange.responseHeaders.set("Allow", "POST")
            return exchange.sendResponseHeaders(405, -1)
        }
        if (exchange.requestURI.rawQuery != null ||
            listOf("Authorization", "Cookie", "Cookie2").any(exchange.requestHeaders::containsKey)) {
            return exchange.sendResponseHeaders(400, -1)
        }
        val contentType = exchange.requestHeaders["Content-Type"]?.singleOrNull()?.substringBefore(';')?.trim()
        if (!contentType.equals("application/json", ignoreCase = true)) return exchange.sendResponseHeaders(415, -1)
        val body = exchange.requestBody.readNBytes(GOOGLE_ASSERTION_LIMIT + 1)
        if (body.size > GOOGLE_ASSERTION_LIMIT) return exchange.sendResponseHeaders(413, -1)
        val response = assertion(body) ?: return exchange.sendResponseHeaders(400, -1)
        exchange.responseHeaders.set("Content-Type", "application/json")
        exchange.sendResponseHeaders(200, response.size.toLong())
        exchange.responseBody.write(response)
    }

    private fun serveCatalog(exchange: HttpExchange, publication: FixtureCatalogPublication) {
        val validator = exchange.requestHeaders["If-None-Match"]?.singleOrNull()
        val catalog = publication.select(validator)
        val status = if (validator == catalog.etag) 304 else 200
        exchange.responseHeaders.set("ETag", catalog.etag)
        exchange.responseHeaders.set("Content-Language", "en")
        exchange.responseHeaders.set("Cache-Control", "public, no-cache")
        if (status == 200) exchange.responseHeaders.set("Content-Type", "application/json")
        observations.record(ApiCall(FixtureMethod.GET, ApiRoute.ANDROID_CATALOG, status))
        exchange.sendResponseHeaders(status, if (status == 200) catalog.body.size.toLong() else -1)
        if (status == 200) exchange.responseBody.write(catalog.body)
    }

    private fun record(method: FixtureMethod, route: ApiRoute?, path: String, status: Int, body: ByteArray, response: ByteArray) {
        when {
            route != null -> observations.record(ApiCall(method, route, status))
            path == "/oauth2/authorize" -> observations.record(Authorization(method, status,
                response.decodeToString().contains("Allow offline access")))
            path == "/oauth2/token" -> {
                val grantType = if (method == FixtureMethod.POST) {
                    body.decodeToString().split('&').filter { it.startsWith("grant_type=") }.singleOrNull()
                } else null
                val grant = when (grantType) {
                    "grant_type=authorization_code" -> TokenGrant.CODE
                    "grant_type=refresh_token" -> TokenGrant.REFRESH
                    else -> TokenGrant.OTHER
                }
                observations.record(TokenCall(grant, status))
            }
        }
    }

    override fun close() {
        server.stop(0)
        threads.shutdownNow()
        requireIntegration(threads.awaitTermination(6, TimeUnit.SECONDS), "Fixture proxy teardown timed out")
    }
}

private fun connectionHeaders(values: List<String>) = values.flatMap { it.split(',') }.map { it.trim().lowercase() }

internal fun readFixtureJwks(tls: SSLContext, origin: String = FIXTURE_ORIGIN, timeoutMs: Int): ByteArray? {
    val connection = URI.create("$origin$JWKS_PATH").toURL().openConnection(Proxy.NO_PROXY) as HttpsURLConnection
    try {
        connection.sslSocketFactory = tls.socketFactory
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = timeoutMs
        connection.readTimeout = timeoutMs
        if (connection.responseCode != 200) return null
        val jwks = connection.inputStream.use { it.readNBytes(65_537) }
        requireIntegration(jwks.size in 1..65_536, "Fixture issuer returned an invalid JWKS size")
        return jwks
    } catch (_: IOException) {
        return null
    } finally {
        connection.disconnect()
    }
}
