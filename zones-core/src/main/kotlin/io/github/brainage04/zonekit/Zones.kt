package io.github.brainage04.zonekit

import java.time.*
import kotlinx.serialization.Serializable
import kotlin.math.*

@Serializable
data class GeoPoint(val lat: Double, val lon: Double) {
    init { require(lat.isFinite() && lat in -90.0..90.0); require(lon.isFinite() && lon in -180.0..180.0) }
}
@Serializable
data class Zone(val id: String, val name: String, val center: GeoPoint, val radiusMetres: Float, val kind: String) {
    init { require(id.isNotBlank()); require(kind.isNotBlank()); require(radiusMetres.isFinite() && radiusMetres > 0) }
}
private const val EARTH_RADIUS_METRES = 6_371_008.8
fun distanceMetres(a: GeoPoint, b: GeoPoint): Double {
    val lat = Math.toRadians(b.lat - a.lat)
    val lon = Math.toRadians(b.lon - a.lon)
    val h = sin(lat / 2).pow(2) + cos(Math.toRadians(a.lat)) * cos(Math.toRadians(b.lat)) * sin(lon / 2).pow(2)
    return 2 * EARTH_RADIUS_METRES * asin(sqrt(h.coerceIn(0.0, 1.0)))
}

data class ZoneTransition(val zoneId: String, val type: Type, val occurredAt: Instant, val id: String) {
    @Serializable
    enum class Type { ENTER, EXIT, DWELL }
}
@Serializable
data class ZoneSnapshot(val zones: Map<String, ZonePresence> = emptyMap())
@Serializable
data class ZonePresence(val inside: Boolean, val occurredAt: Long, val lastType: String)
class ZoneStateMachine(snapshot: ZoneSnapshot = ZoneSnapshot(), private val debounceDwell: Boolean = true, private val debounceExit: Boolean = true) {
    private val states = snapshot.zones.toMutableMap()
    fun accept(t: ZoneTransition): Boolean {
        val old = states[t.zoneId]
        val time = t.occurredAt.toEpochMilli()
        if (old != null && time <= old.occurredAt) return false
        val inside = t.type != ZoneTransition.Type.EXIT
        val duplicate = old != null && old.inside == inside &&
            (t.type != ZoneTransition.Type.EXIT || debounceExit) &&
            (t.type != ZoneTransition.Type.DWELL || debounceDwell && old.lastType == ZoneTransition.Type.DWELL.name)
        states[t.zoneId] = ZonePresence(inside, time, if (duplicate) old!!.lastType else t.type.name)
        return !duplicate
    }
    fun presence(zoneId: String): ZonePresence? = states[zoneId]
    fun snapshot() = ZoneSnapshot(states.toMap())
}

enum class DepartureVerdict { OFFICE_DAY_CANDIDATE, OUTSIDE_WINDOW, NOT_WORKDAY, NOT_A_DEPARTURE }
class WorkdayDepartureDetector(
    private val zoneId: String = "home",
    private val windowStart: LocalTime = DEFAULT_WINDOW_START,
    private val windowEnd: LocalTime = DEFAULT_WINDOW_END,
    private val zone: ZoneId,
    private val isWorkday: (LocalDate) -> Boolean,
) {
    init { require(windowStart < windowEnd) }
    fun classify(t: ZoneTransition): DepartureVerdict {
        if (t.zoneId != zoneId || t.type != ZoneTransition.Type.EXIT) return DepartureVerdict.NOT_A_DEPARTURE
        val local = t.occurredAt.atZone(zone)
        if (!isWorkday(local.toLocalDate())) return DepartureVerdict.NOT_WORKDAY
        return if (local.toLocalTime() >= windowStart && local.toLocalTime() < windowEnd)
            DepartureVerdict.OFFICE_DAY_CANDIDATE else DepartureVerdict.OUTSIDE_WINDOW
    }
    companion object {
        val DEFAULT_WINDOW_START: LocalTime = LocalTime.of(7, 0)
        val DEFAULT_WINDOW_END: LocalTime = LocalTime.of(9, 0)
    }
}
@Serializable
data class ZoneEventDto(val id: String, val zone: String, val transition: String, val occurredAt: Long)
fun ZoneTransition.toDto(zone: Zone) = ZoneEventDto(id, zone.kind, type.name.lowercase(java.util.Locale.ROOT), occurredAt.toEpochMilli())
interface ZoneEventOutbox {
    fun enqueue(event: ZoneEventDto)
    fun pending(): List<ZoneEventDto>
    fun markDelivered(id: String)
    fun contains(id: String): Boolean
}
class InMemoryZoneEventOutbox(
    initialEvents: List<ZoneEventDto> = emptyList(),
    completedIds: Set<String> = emptySet(),
) : ZoneEventOutbox {
    private val known = completedIds.toMutableSet()
    private val events = linkedMapOf<String, ZoneEventDto>()
    init { initialEvents.forEach(::enqueue) }
    override fun enqueue(event: ZoneEventDto) { if (known.add(event.id)) events[event.id] = event }
    override fun pending() = events.values.toList()
    override fun markDelivered(id: String) { events.remove(id) }
    override fun contains(id: String) = id in known
}
