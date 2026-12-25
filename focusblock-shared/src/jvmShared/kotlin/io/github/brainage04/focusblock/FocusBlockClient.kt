package io.github.brainage04.focusblock

import io.github.brainage04.zonekit.ZoneEventDto
import io.github.brainage04.zonekit.android.*
import java.net.URI
import kotlinx.serialization.json.JsonObject

sealed interface FocusBlockResult {
    data class Success(val body: JsonObject) : FocusBlockResult
    data class Refused(val error: String, val status: Int) : FocusBlockResult
    data class Retryable(val error: String) : FocusBlockResult
}
private const val LOOPBACK = "127.0.0.1"

class FocusBlockClient(baseUrl: String, token: String) {
    private val http = WebhookEmitter(baseUrl, token)
    init {
        val endpoint = URI(baseUrl)
        val host = endpoint.host.trimEnd('.')
        require(endpoint.scheme != "http" || host.endsWith(".ts.net", ignoreCase = true) || host == LOOPBACK) {
            "HTTP requires a tailnet device hostname, not ${endpoint.host}"
        }
    }
    fun state() = map(http.request("GET", "/v1/state"))
    fun lunch(minutes: Int = LunchDuration.DEFAULT_MINUTES): FocusBlockResult {
        require(minutes >= LunchDuration.MIN_MINUTES) { "lunch needs at least ${LunchDuration.MIN_MINUTES} minutes" }
        return map(http.request("POST", "/v1/lunch", "{\"minutes\":$minutes}"))
    }
    fun resume() = map(http.request("POST", "/v1/resume", "{}"))
    fun zoneEvent(event: ZoneEventDto) = map(http.emit(event))
    private fun map(result: HttpResult): FocusBlockResult = when (result) {
        is HttpResult.Delivered -> FocusBlockResult.Success(result.body)
        is HttpResult.Rejected -> FocusBlockResult.Refused(result.reason, result.status)
        is HttpResult.Retryable -> FocusBlockResult.Retryable(result.reason)
    }
}
