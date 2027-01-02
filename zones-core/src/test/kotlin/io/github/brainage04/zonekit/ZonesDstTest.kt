package io.github.brainage04.zonekit

import java.time.*
import org.junit.Assert.*
import org.junit.Test

class ZonesDstTest {
    private val newYork = ZoneId.of("America/New_York")
    private fun event(instant: String) = ZoneTransition("home", ZoneTransition.Type.EXIT, Instant.parse(instant), "event")
    private fun detector(zone: ZoneId, start: LocalTime, end: LocalTime, isWorkday: (LocalDate) -> Boolean = { true }) =
        WorkdayDepartureDetector(zone = zone, windowStart = start, windowEnd = end, isWorkday = isWorkday)

    @Test fun foldRepeatsLocalWindowTimes() {
        val detector = detector(newYork, LocalTime.of(1, 0), LocalTime.of(2, 0))
        assertEquals(DepartureVerdict.OFFICE_DAY_CANDIDATE, detector.classify(event("2026-11-01T05:30:00Z")))
        assertEquals(DepartureVerdict.OFFICE_DAY_CANDIDATE, detector.classify(event("2026-11-01T06:30:00Z")))
        assertEquals(DepartureVerdict.OUTSIDE_WINDOW, detector.classify(event("2026-11-01T04:30:00Z")))
        assertEquals(DepartureVerdict.OUTSIDE_WINDOW, detector.classify(event("2026-11-01T07:00:00Z")))
    }

    @Test fun gapSkipsNonexistentLocalWindowTimes() {
        val skipped = detector(newYork, LocalTime.of(2, 0), LocalTime.of(3, 0))
        assertEquals(DepartureVerdict.OUTSIDE_WINDOW, skipped.classify(event("2026-03-08T06:59:59Z")))
        assertEquals(DepartureVerdict.OUTSIDE_WINDOW, skipped.classify(event("2026-03-08T07:00:00Z")))
        val after = detector(newYork, LocalTime.of(3, 0), LocalTime.of(4, 0))
        assertEquals(DepartureVerdict.OFFICE_DAY_CANDIDATE, after.classify(event("2026-03-08T07:30:00Z")))
        assertEquals(DepartureVerdict.OUTSIDE_WINDOW, after.classify(event("2026-03-08T06:30:00Z")))
    }

    @Test fun midnightFoldUsesTheRepeatedPreviousLocalDate() {
        val gooseBay = ZoneId.of("America/Goose_Bay")
        val detector = detector(gooseBay, LocalTime.of(23, 0), LocalTime.of(23, 59))
        assertEquals(DepartureVerdict.OFFICE_DAY_CANDIDATE, detector.classify(event("2010-11-07T02:30:00Z")))
        assertEquals(DepartureVerdict.OFFICE_DAY_CANDIDATE, detector.classify(event("2010-11-07T03:30:00Z")))
    }

    @Test fun workdayPredicateReceivesTheConfiguredZonesLocalDate() {
        val brisbane = ZoneId.of("Australia/Brisbane")
        val seen = mutableListOf<LocalDate>()
        val detector = detector(brisbane, LocalTime.of(7, 0), LocalTime.of(9, 0)) {
            seen += it
            it.dayOfWeek != DayOfWeek.SATURDAY && it.dayOfWeek != DayOfWeek.SUNDAY
        }
        // 2026-12-11T21:30Z is Friday in UTC but Saturday 07:30 in Brisbane.
        assertEquals(DepartureVerdict.NOT_WORKDAY, detector.classify(event("2026-12-11T21:30:00Z")))
        assertEquals(listOf(LocalDate.of(2026, 12, 12)), seen.toList())
    }
}
