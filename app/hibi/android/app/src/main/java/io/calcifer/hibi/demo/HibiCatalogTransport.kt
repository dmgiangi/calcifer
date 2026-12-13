package io.calcifer.hibi.demo

import android.content.Context
import android.net.http.HttpEngine
import android.net.http.HttpException
import android.net.http.UrlRequest
import android.net.http.UrlResponseInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.ByteBuffer
import kotlin.coroutines.resume

internal class HibiCatalogDownload(val bytes: ByteArray, val etag: String?)

internal fun interface HibiCatalogFetcher {
    suspend fun fetch(locale: String, etag: String?): HibiCatalogDownload?
}

private val entityTag = Regex("(?:W/)?\"[!#-~]*\"")
internal fun String?.usableHibiEtag(): String? = this?.takeIf { it.length <= 512 && entityTag.matches(it) }

private fun hibiCatalogOrigin(origin: String): URI {
    val uri = URI(origin)
    require(uri.scheme == "https" && uri.host != null && uri.rawUserInfo == null &&
        uri.rawPath == "" && uri.rawQuery == null && uri.rawFragment == null &&
        (uri.port == -1 || uri.port in 1..65535))
    return uri
}

internal fun hibiCatalogUrl(origin: String, locale: String): String {
    require(locale == "en" || locale == "it")
    return hibiCatalogOrigin(origin).resolve("/api/v1/i18n/android?locale=$locale").toASCIIString()
}

/** Android's HttpEngine does not use the VM-wide cookie handler or HTTP authenticator. */
internal class HibiCatalogTransport(context: Context, private val origin: String) : HibiCatalogFetcher, ShoppingCatalogFetcher {
    private val engine by lazy {
        HttpEngine.Builder(context.applicationContext)
            .setEnableHttpCache(HttpEngine.Builder.HTTP_CACHE_DISABLED, 0)
            .setEnableQuic(false)
            .build()
    }

    override suspend fun fetch(locale: String, etag: String?): HibiCatalogDownload? =
        download(hibiCatalogUrl(origin, locale), etag, HIBI_CATALOG_MAX_BYTES, "application/json")

    override suspend fun shoppingManifest(etag: String?): HibiCatalogDownload? = download(
        hibiCatalogOrigin(origin).resolve("/api/v1/shopping/catalog/manifest?schemaVersion=1").toASCIIString(),
        etag, HIBI_SHOPPING_MANIFEST_LIMIT, "application/json",
    )

    override suspend fun shoppingObject(digest: String, limit: Int, media: String): ByteArray? {
        require(hibiShoppingDigest.matches(digest))
        val url = hibiCatalogOrigin(origin).resolve("/api/v1/shopping/catalog/files/$digest").toASCIIString()
        return download(url, null, limit, media)?.bytes
    }

    private suspend fun download(url: String, etag: String?, limit: Int, media: String): HibiCatalogDownload? = withTimeoutOrNull(8_000) {
        suspendCancellableCoroutine { result ->
            val callback = object : UrlRequest.Callback {
                private val bytes = ByteArrayOutputStream()
                private val chunk = ByteArray(8192)

                override fun onRedirectReceived(request: UrlRequest, info: UrlResponseInfo, newLocationUrl: String) {
                    request.cancel()
                }

                override fun onResponseStarted(request: UrlRequest, info: UrlResponseInfo) {
                    val length = info.header("Content-Length")?.toLongOrNull()
                    if (info.httpStatusCode != 200 || (length != null && length > limit)) {
                        // Includes 304 and HTTP errors. Do not consume their bodies or follow up with auth.
                        request.cancel()
                    } else {
                        request.read(ByteBuffer.allocateDirect(chunk.size))
                    }
                }

                override fun onReadCompleted(request: UrlRequest, info: UrlResponseInfo, buffer: ByteBuffer) {
                    buffer.flip()
                    val count = buffer.remaining()
                    if (bytes.size() + count > limit) {
                        request.cancel()
                        return
                    }
                    buffer.get(chunk, 0, count)
                    bytes.write(chunk, 0, count)
                    buffer.clear()
                    request.read(buffer)
                }

                override fun onSucceeded(request: UrlRequest, info: UrlResponseInfo) {
                    result.resume(HibiCatalogDownload(bytes.toByteArray(), info.header("ETag").usableHibiEtag()))
                }

                override fun onFailed(request: UrlRequest, info: UrlResponseInfo?, error: HttpException) {
                    result.resume(null)
                }

                override fun onCanceled(request: UrlRequest, info: UrlResponseInfo?) {
                    result.resume(null)
                }
            }
            val request = engine.newUrlRequestBuilder(url, Dispatchers.IO.asExecutor(), callback)
                .setHttpMethod("GET")
                .setCacheDisabled(true)
                .addHeader("Accept", media)
                .apply { etag.usableHibiEtag()?.let { addHeader("If-None-Match", it) } }
                .build()
            request.start()
            result.invokeOnCancellation { request.cancel() }
        }
    }

    private fun UrlResponseInfo.header(name: String): String? =
        headers.asList.filter { it.key.equals(name, ignoreCase = true) }.singleOrNull()?.value
}
