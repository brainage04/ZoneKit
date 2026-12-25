package io.github.brainage04.zonekit

import java.time.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class ZonesTest {
    private val brisbane = ZoneId.of("Australia/Brisbane")
    private fun event(local: String, zone: ZoneId = brisbane, type: ZoneTransition.Type = ZoneTransition.Type.EXIT, id: String = "event") =
        ZoneTransition("home", type, LocalDateTime.parse(local).atZone(zone).toInstant(), id)
    private fun detector(zone: ZoneId = brisbane, holiday: LocalDate? = null) = WorkdayDepartureDetector(zone = zone,
        isWorkday = { it.dayOfWeek !in setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY) && it != holiday })
    @Test fun departureWindowBoundariesUseOccurrenceTime() {
        val detector = detector()
        for (time in listOf("07:00:00", "08:59:59")) assertEquals(DepartureVerdict.OFFICE_DAY_CANDIDATE, detector.classify(event("2026-12-14T$time")))
        for (time in listOf("06:59:59", "09:00:00")) assertEquals(DepartureVerdict.OUTSIDE_WINDOW, detector.classify(event("2026-12-14T$time")))
    }
    @Test fun excludesWeekendHolidayAndNonDeparture() {
        assertEquals(DepartureVerdict.NOT_WORKDAY, detector().classify(event("2026-12-12T07:00:00")))
        assertEquals(DepartureVerdict.NOT_WORKDAY, detector(holiday = LocalDate.of(2026, 12, 25)).classify(event("2026-12-25T07:00:00")))
        assertEquals(DepartureVerdict.NOT_A_DEPARTURE, detector().classify(event("2026-12-14T07:00:00", type = ZoneTransition.Type.ENTER)))
        assertEquals(DepartureVerdict.NOT_A_DEPARTURE, detector().classify(event("2026-12-14T07:00:00").copy(zoneId = "office")))
        assertEquals(DepartureVerdict.NOT_A_DEPARTURE, detector().classify(event("2026-12-14T07:00:00", type = ZoneTransition.Type.DWELL)))
    }
    @Test fun dstZoneUsesLocalTimeInSummerAndWinter() {
        val ny = ZoneId.of("America/New_York")
        val summer = event("2026-07-13T07:00:00", ny)
        val winter = event("2026-12-14T07:00:00", ny)
        assertEquals(Instant.parse("2026-07-13T11:00:00Z"), summer.occurredAt)
        assertEquals(Instant.parse("2026-12-14T12:00:00Z"), winter.occurredAt)
        assertEquals(DepartureVerdict.OFFICE_DAY_CANDIDATE, detector(ny).classify(summer))
        assertEquals(DepartureVerdict.OFFICE_DAY_CANDIDATE, detector(ny).classify(winter))
        assertEquals(DepartureVerdict.OUTSIDE_WINDOW, detector(ny).classify(event("2026-07-13T09:00:00", ny)))
    }
    @Test fun configurableWindowAndZoneId() {
        val custom = WorkdayDepartureDetector("base", LocalTime.NOON, LocalTime.of(13, 0), brisbane) { true }
        assertEquals(DepartureVerdict.OFFICE_DAY_CANDIDATE, custom.classify(event("2026-12-14T12:00:00").copy(zoneId = "base")))
    }
    @Test fun stateMachineDebouncesRestoresAndRejectsStaleEvents() {
        val machine = ZoneStateMachine()
        val enter = event("2026-12-14T07:00:00", type = ZoneTransition.Type.ENTER)
        assertTrue(machine.accept(enter))
        assertFalse(machine.accept(enter.copy(id = "same-time")))
        assertFalse(machine.accept(enter.copy(occurredAt = enter.occurredAt.plusSeconds(2))))
        assertFalse(machine.accept(enter.copy(type = ZoneTransition.Type.EXIT, occurredAt = enter.occurredAt.plusSeconds(1))))
        assertTrue(machine.accept(enter.copy(type = ZoneTransition.Type.DWELL, occurredAt = enter.occurredAt.plusSeconds(3))))
        assertFalse(machine.accept(enter.copy(type = ZoneTransition.Type.DWELL, occurredAt = enter.occurredAt.plusSeconds(4))))
        assertFalse(machine.accept(enter.copy(occurredAt = enter.occurredAt.plusMillis(4500))))
        assertFalse(machine.accept(enter.copy(type = ZoneTransition.Type.DWELL, occurredAt = enter.occurredAt.plusMillis(4600))))
        val restored = ZoneStateMachine(Json.decodeFromString<ZoneSnapshot>(Json.encodeToString(machine.snapshot())))
        assertFalse(restored.accept(enter))
        assertTrue(restored.accept(enter.copy(type = ZoneTransition.Type.EXIT, occurredAt = enter.occurredAt.plusSeconds(5))))
        assertFalse(restored.accept(enter.copy(type = ZoneTransition.Type.EXIT, occurredAt = enter.occurredAt.plusSeconds(6))))
        assertFalse(restored.snapshot().zones.getValue("home").inside)
    }
    @Test fun parkingCanAcceptRepeatedDwellAfterAMissedExit() {
        val machine = ZoneStateMachine(debounceDwell = false)
        val first = event("2026-12-14T07:00:00", type = ZoneTransition.Type.DWELL)
        assertTrue(machine.accept(first))
        val restored = ZoneStateMachine(machine.snapshot(), debounceDwell = false)
        assertTrue(restored.accept(first.copy(id = "next-arrival", occurredAt = first.occurredAt.plusSeconds(3600))))
        assertFalse(restored.accept(first))
    }
    @Test fun outboxIsOrderedAndIdempotentAcrossDelivery() {
        val outbox = InMemoryZoneEventOutbox()
        val first = ZoneEventDto("1", "home", "exit", 10)
        val second = first.copy(id = "2", occurredAt = 20)
        outbox.enqueue(first); outbox.enqueue(second); outbox.enqueue(first)
        assertEquals(listOf(first, second), outbox.pending())
        assertEquals(listOf(first, second), outbox.pending())
        outbox.markDelivered("1"); outbox.enqueue(first)
        assertEquals(listOf(second), outbox.pending())
        outbox.markDelivered("missing"); outbox.markDelivered("2")
        assertTrue(outbox.pending().isEmpty())
    }
    @Test fun distanceAndWireRole() {
        assertEquals(0.0, distanceMetres(GeoPoint(0.0, 0.0), GeoPoint(0.0, 0.0)), 0.0)
        assertEquals(111195.08, distanceMetres(GeoPoint(0.0, 0.0), GeoPoint(0.0, 1.0)), 0.1)
        val transition = event("2026-12-14T07:00:00", type = ZoneTransition.Type.DWELL)
        val dto = transition.toDto(Zone("local-id", "Office", GeoPoint(0.0, 0.0), 150f, "office"))
        assertEquals("office", dto.zone); assertEquals("dwell", dto.transition)
        assertEquals(transition.occurredAt.toEpochMilli(), dto.occurredAt)
        assertEquals(dto, Json.decodeFromString<ZoneEventDto>(Json.encodeToString(dto)))
    }
    @Test(expected = IllegalArgumentException::class) fun invalidCoordinateRejected() { GeoPoint(Double.NaN, 0.0) }
    @Test(expected = IllegalArgumentException::class) fun invalidRadiusRejected() { Zone("id", "Name", GeoPoint(0.0, 0.0), 0f, "home") }
    @Test(expected = IllegalArgumentException::class) fun invalidWindowRejected() { WorkdayDepartureDetector(windowStart = LocalTime.NOON, windowEnd = LocalTime.NOON, zone = brisbane) { true } }
}
