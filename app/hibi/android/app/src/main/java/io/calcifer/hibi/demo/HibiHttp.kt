package io.calcifer.hibi.demo

import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.URI
import javax.net.ssl.HttpsURLConnection

internal class HibiHttpStatus(val status: Int) : IOException()

internal fun hibiApi(origin: String, access: String, call: HibiApiRequest): JSONObject = hibiJson(
    "$origin${call.path}", method = call.method, body = call.body?.toString(), bearer = access,
    success = call.success, rejected = { status, error ->
        val code = try { error()?.optString("error") } catch (_: Exception) { null }
        throw HibiApiFailure(hibiApiError(status, code))
    },
)

internal fun hibiJson(
    url: String,
    method: String = "GET",
    body: String? = null,
    contentType: String = "application/json",
    bearer: String? = null,
    success: Int = 200,
    rotating: Boolean = false,
    rejected: (Int, () -> JSONObject?) -> Unit = { _, _ -> },
): JSONObject {
    val request = URI(url).toURL().openConnection() as HttpsURLConnection
    try {
        request.connectTimeout = 8_000
        request.readTimeout = 8_000
        request.useCaches = false
        request.instanceFollowRedirects = false
        request.setRequestProperty("Accept", "application/json")
        if (bearer != null) request.setRequestProperty("Authorization", "Bearer $bearer")
        request.requestMethod = method
        if (method != "GET") {
            val bytes = body.orEmpty().toByteArray(Charsets.UTF_8)
            request.doOutput = true
            if (body != null) request.setRequestProperty("Content-Type", contentType)
            // Stream mutations (including bodyless POST and DELETE) to prevent transparent replays.
            request.setFixedLengthStreamingMode(bytes.size)
            request.setRequestProperty("Connection", "close")
            if (rotating) {
                try { request.connect() } catch (_: IOException) {
                    // The refresh credential is only in the body, which has not been written.
                    throw HibiRefreshNotSent()
                }
            }
            request.outputStream.use { it.write(bytes) }
        }
        val status = request.responseCode
        if (bearer != null && status == 401) throw HibiUnauthorized()
        if (bearer != null && status == 403) throw HibiForbidden()
        if (status != success) {
            rejected(status) { request.errorStream?.let(::readJson) }
            throw HibiHttpStatus(status)
        }
        return if (status == 204) JSONObject() else readJson(request.inputStream)
    } finally {
        request.disconnect()
    }
}

private fun readJson(input: InputStream): JSONObject {
    val bytes = input.use { it.readNBytes(65_537) }
    require(bytes.size <= 65_536)
    return JSONObject(String(bytes, Charsets.UTF_8))
}

internal fun hibiLifetimeMs(json: JSONObject): Long {
    val seconds = when (val value = json.get("expires_in")) {
        is Int -> value.toLong()
        is Long -> value
        else -> error("Invalid lifetime")
    }
    require(seconds in 1..86_400)
    return seconds * 1_000
}
