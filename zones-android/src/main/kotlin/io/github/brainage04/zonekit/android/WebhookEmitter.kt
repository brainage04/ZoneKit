package io.github.brainage04.zonekit.android

import io.github.brainage04.zonekit.ZoneEventDto
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

sealed interface HttpResult {
    data class Delivered(val body: JsonObject) : HttpResult
    data class Retryable(val reason: String, val authenticationRejected: Boolean = false) : HttpResult
    data class Rejected(val status: Int, val reason: String) : HttpResult
}
class WebhookEmitter(private val baseUrl: String, private val token: String) {
    init {
        val uri = URI(baseUrl)
        require(uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() && uri.userInfo == null && uri.query == null && uri.fragment == null) { "Server URL must be an HTTP or HTTPS base URL" }
        require(token.isNotBlank()) { "Bearer token is required" }
    }
    fun emit(event: ZoneEventDto): HttpResult = when (val result = request("POST", "/v1/zone-events", Json.encodeToString(event))) {
        is HttpResult.Rejected -> when (result.status) {
            400 -> result
            401 -> HttpResult.Retryable("token rejected", authenticationRejected = true)
            else -> HttpResult.Retryable("HTTP ${result.status}: ${result.reason}")
        }
        else -> result
    }
    fun request(method: String, path: String, body: String? = null): HttpResult {
        val connection = URI(baseUrl.trimEnd('/') + path).toURL().openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.instanceFollowRedirects = false
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("Accept", "application/json")
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (status >= 500) return HttpResult.Retryable("Server returned $status")
            val parsed = try { Json.parseToJsonElement(text).jsonObject } catch (_: IllegalArgumentException) {
                return if (status in 200..299) HttpResult.Retryable("Invalid JSON response") else HttpResult.Rejected(status, "HTTP $status")
            }
            return if (status in 200..299) {
                if (parsed["ok"] == JsonPrimitive(true)) HttpResult.Delivered(parsed)
                else HttpResult.Retryable("Response did not acknowledge ok: true")
            } else HttpResult.Rejected(status, (parsed["error"] as? JsonPrimitive)?.contentOrNull ?: "HTTP $status")
        } catch (e: IOException) {
            return HttpResult.Retryable(e.javaClass.simpleName)
        } finally { connection.disconnect() }
    }
    companion object {
        const val CONNECT_TIMEOUT_MS = 10_000
        const val READ_TIMEOUT_MS = 15_000
    }
}
