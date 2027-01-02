package io.github.brainage04.focusblock

import io.github.brainage04.zonekit.*
import io.github.brainage04.zonekit.android.*
import java.time.*
import kotlinx.serialization.json.*

fun officeZoneFrom(response: JsonObject): Zone {
    val office = response.getValue("config").jsonObject.getValue("office").jsonObject
    return Zone("office", office.getValue("name").jsonPrimitive.content,
        GeoPoint(office.getValue("latitude").jsonPrimitive.double, office.getValue("longitude").jsonPrimitive.double),
        office.getValue("radiusMetres").jsonPrimitive.float, "office")
}
data class ServerStatus(val officeInside: Boolean?, val lunchTaken: Boolean?, val lunchEnd: Long?) {
    val officePresence: String get() = when (officeInside) { true -> "inside"; false -> "outside"; null -> "unknown" }
    val lunchStatus: String get() = when (lunchTaken) { true -> "taken"; false -> "not taken"; null -> "unknown" }
    companion object {
        fun from(response: JsonObject?): ServerStatus {
            val office = (response?.get("state") as? JsonObject)?.get("office") as? JsonObject
            val lunch = response?.get("lunch") as? JsonObject
            return ServerStatus((office?.get("inside") as? JsonPrimitive)?.booleanOrNull,
                (lunch?.get("taken") as? JsonPrimitive)?.booleanOrNull, (lunch?.get("end") as? JsonPrimitive)?.longOrNull)
        }
    }
}
fun connectFocusBlock(store: ZoneFileStore, baseUrl: String, token: String): FocusBlockResult {
    val requestStarted = store.beginServerRequest()
    val result = FocusBlockClient(baseUrl, token).state()
    if (result is FocusBlockResult.Success) {
        store.update { state ->
            // A later delivery on the old connection can update its status, but it is not
            // another Save. Only a more recent verified Save can supersede this one.
            if (requestStarted < state.connectionRequestStarted) return@update state
            val sameConnection = state.serverUrl == baseUrl && state.token == token
            val base = if (sameConnection) state else state.copy(serverResponseStarted = 0)
            applyServerResponse(base, result.body, requestStarted).copy(
                serverUrl = baseUrl, token = token, webhookEnabled = true,
                connectionRequestStarted = requestStarted,
                deliveryRetryDelaySeconds = DELIVERY_RETRY_SECONDS, deliveryFailures = 0, registrationFailures = 0)
        }
    }
    return result
}
fun possibleOfficeDay(response: JsonObject?, pending: List<ZoneEventDto>, now: Instant, localZone: ZoneId = ZoneId.systemDefault()): Boolean {
    val window = try {
        response?.get("config")?.let { config -> config.jsonObject["departureWindow"]?.let { it.jsonObject } }
    } catch (_: IllegalArgumentException) { return false }
    val zone: ZoneId
    val detector: WorkdayDepartureDetector
    try {
        zone = if (window == null) localZone else ZoneId.of(window.getValue("timeZone").jsonPrimitive.content)
        detector = WorkdayDepartureDetector(
            windowStart = if (window == null) WorkdayDepartureDetector.DEFAULT_WINDOW_START else LocalTime.parse(window.getValue("start").jsonPrimitive.content),
            windowEnd = if (window == null) WorkdayDepartureDetector.DEFAULT_WINDOW_END else LocalTime.parse(window.getValue("end").jsonPrimitive.content),
            zone = zone, isWorkday = { it.dayOfWeek != DayOfWeek.SATURDAY && it.dayOfWeek != DayOfWeek.SUNDAY })
    } catch (_: DateTimeException) { return false }
      catch (_: IllegalArgumentException) { return false }
      catch (_: NoSuchElementException) { return false }
    return pending.any { event ->
        val occurredAt = Instant.ofEpochMilli(event.occurredAt)
        event.zone == "home" && event.transition == "exit" && occurredAt.atZone(zone).toLocalDate() == now.atZone(zone).toLocalDate() &&
            detector.classify(ZoneTransition("home", ZoneTransition.Type.EXIT, occurredAt, event.id)) == DepartureVerdict.OFFICE_DAY_CANDIDATE
    }
}

const val MAX_HOME_ACCURACY_METRES = 100f
fun acceptableHomeAccuracy(metres: Float): Boolean = metres.isFinite() && metres >= 0 && metres <= MAX_HOME_ACCURACY_METRES

fun applyServerResponse(state: ZoneStoreState, response: JsonObject,
    requestStarted: Long, observedAt: Instant = Instant.now()): ZoneStoreState {
    val accepted = state.withServerResponse(response, requestStarted, observedAt)
    if (accepted === state) return state
    val office = officeZoneFrom(response)
    return accepted.copy(zones = state.zones.filterNot { it.kind == "office" } + office)
}

fun currentServerResponse(state: ZoneStoreState, now: Instant): JsonObject? {
    val response = state.serverResponse ?: return null
    val zone = serverTimeZone(response) ?: return null
    if (state.serverResponseDate == now.atZone(zone).toLocalDate().toString()) return response
    return buildJsonObject {
        response["config"]?.let { put("config", it) }
    }
}

fun executeCommand(store: ZoneFileStore, action: (FocusBlockClient) -> FocusBlockResult): FocusBlockResult {
    val settings = store.read()
    val started = store.beginServerRequest()
    val result = action(FocusBlockClient(settings.serverUrl, settings.token))
    if (result is FocusBlockResult.Success) store.update {
        if (it.deliveryConnection() != settings.deliveryConnection()) it else applyServerResponse(it, result.body, started)
    }
    return result
}

fun localZone(state: ZoneStoreState): String {
    val home = state.snapshot.zones["home"]
    val office = state.snapshot.zones["office"]
    if (home?.inside == true && (office?.inside != true || home.occurredAt > office.occurredAt)) return "home"
    if (office?.inside == true && (home == null || office.occurredAt >= home.occurredAt)) return "office"
    return if (state.zones.isEmpty() || state.zones.any { it.id !in state.snapshot.zones }) "unknown" else "elsewhere"
}

fun observeRegistrationPermissions(store: ZoneFileStore, hasPermissions: Boolean, force: Boolean = false): Boolean {
    if (!hasPermissions) {
        store.invalidateRegistration("Fine and background location permissions required")
        return false
    }
    return force || store.read().needsRegistration()
}

fun serverTimeZone(response: JsonObject?): ZoneId? = try {
    val window = response?.get("config")?.jsonObject?.get("departureWindow")?.jsonObject
    if (window == null) ZoneId.systemDefault() else ZoneId.of(window.getValue("timeZone").jsonPrimitive.content)
} catch (_: DateTimeException) { null }
  catch (_: IllegalArgumentException) { null }
  catch (_: NoSuchElementException) { null }

data class OfficeDayDate(val date: LocalDate, val nextBoundary: Instant)
fun officeDayDate(now: Instant, zone: ZoneId): OfficeDayDate {
    val date = now.atZone(zone).toLocalDate()
    return OfficeDayDate(date, date.plusDays(1).atStartOfDay(zone).toInstant())
}

fun officeDayClock(
    zone: ZoneId,
    now: () -> Instant = { Instant.now() },
    awaitBoundary: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
): kotlinx.coroutines.flow.Flow<Instant> = kotlinx.coroutines.flow.flow {
    while (true) {
        val instant = now()
        emit(instant)
        awaitBoundary(Duration.between(instant, officeDayDate(instant, zone).nextBoundary).toMillis().coerceAtLeast(1))
    }
}
