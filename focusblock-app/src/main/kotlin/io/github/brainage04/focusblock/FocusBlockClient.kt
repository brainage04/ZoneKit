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
class FocusBlockClient(baseUrl: String, token: String) {
    private val http = WebhookEmitter(baseUrl, token)
    init {
        val endpoint = URI(baseUrl)
        require(endpoint.scheme != "http" || !endpoint.host.trimEnd('.').equals("ts.net", ignoreCase = true)) {
            "HTTP requires a tailnet device hostname, not ts.net"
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
