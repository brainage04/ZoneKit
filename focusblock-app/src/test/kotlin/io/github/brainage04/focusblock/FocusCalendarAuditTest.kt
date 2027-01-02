package io.github.brainage04.focusblock

import com.sun.net.httpserver.HttpServer
import io.github.brainage04.zonekit.*
import io.github.brainage04.zonekit.android.*
import java.io.File
import java.net.InetSocketAddress
import java.time.*
import java.util.concurrent.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FocusCalendarAuditTest {
    @get:Rule val temporary = TemporaryFolder()
    private val waitSeconds = 5L
    private val brisbane = ZoneId.of("Australia/Brisbane")
    private val mondayNow = Instant.parse("2026-12-14T00:00:00Z")
    private val mondayExit = ZoneEventDto("exit", "home", "exit", Instant.parse("2026-12-13T21:30:00Z").toEpochMilli())

    private fun response(officeName: String, inside: Boolean, phase: String, taken: Boolean) = Json.parseToJsonElement("""
        {"ok":true,"config":{"office":{"name":"$officeName","latitude":0,"longitude":0,"radiusMetres":150},
        "departureWindow":{"start":"07:00","end":"09:00","timeZone":"UTC"}},
        "state":{"office":{"inside":$inside,"day":true},"phase":"$phase"},"lunch":{"taken":$taken,"end":null}}
    """).jsonObject

    @Test fun staleConnectResponseDoesNotReplaceANewerConnectionOrSnapshot() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val oldBody = response("Old", false, "away", false)
        val newBody = response("New", true, "work", true)
        val oldServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val newServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        oldServer.createContext("/") { exchange ->
            entered.countDown()
            check(release.await(waitSeconds, TimeUnit.SECONDS))
            val bytes = oldBody.toString().toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        newServer.createContext("/") { exchange ->
            val bytes = newBody.toString().toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        val serverThreads = Executors.newCachedThreadPool()
        oldServer.executor = serverThreads
        newServer.executor = serverThreads
        oldServer.start(); newServer.start()
        val clientThread = Executors.newSingleThreadExecutor()
        try {
            val store = ZoneStore.get(File(temporary.root, "stale-connect.json"))
            val oldUrl = "http://127.0.0.1:${oldServer.address.port}"
            val newUrl = "http://127.0.0.1:${newServer.address.port}"
            val oldConnect = clientThread.submit<FocusBlockResult> { connectFocusBlock(store, oldUrl, "old-token") }
            assertTrue(entered.await(waitSeconds, TimeUnit.SECONDS))
            assertTrue(connectFocusBlock(store, newUrl, "new-token") is FocusBlockResult.Success)
            val before = store.update { it.copy(deliveryFailures = 2, deliveryRetryDelaySeconds = 120, registrationFailures = 1) }
            release.countDown()
            assertTrue(oldConnect.get(waitSeconds, TimeUnit.SECONDS) is FocusBlockResult.Success)
            val after = store.read()
            assertEquals(newUrl, after.serverUrl)
            assertEquals("new-token", after.token)
            assertEquals(newBody, after.serverResponse)
            assertEquals("New", after.zones.single { it.kind == "office" }.name)
            assertEquals(before.serverResponseStarted, after.serverResponseStarted)
            assertEquals(before.serverRequestSequence, after.serverRequestSequence)
            assertEquals(2, after.deliveryFailures)
            assertEquals(120L, after.deliveryRetryDelaySeconds)
            assertEquals(1, after.registrationFailures)
        } finally {
            release.countDown()
            oldServer.stop(0); newServer.stop(0)
            clientThread.shutdownNow(); serverThreads.shutdownNow()
            assertTrue(clientThread.awaitTermination(waitSeconds, TimeUnit.SECONDS))
            assertTrue(serverThreads.awaitTermination(waitSeconds, TimeUnit.SECONDS))
        }
    }

    @Test fun newerDeliveryOnOldConnectionCannotCancelAVerifiedSave() {
        val file = File(temporary.root, "switch.json")
        val store = ZoneStore.get(file)
        val old = response("Old", false, "away", false)
        val fresh = response("New", true, "work", true)
        store.update {
            applyServerResponse(it, old, 1).copy(serverUrl = "http://127.0.0.1:1",
                token = "old", webhookEnabled = true)
        }
        store.recordManual(ZoneTransition("office", ZoneTransition.Type.ENTER, mondayNow, "arrival"))
        val previous = store.read().deliveryConnection()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            // The old worker finishes after Save started, before the new server responds.
            store.complete("arrival", previous, "Delivered", old, store.beginServerRequest())
            val bytes = fresh.toString().toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val url = "http://127.0.0.1:${server.address.port}"
        try {
            assertTrue(connectFocusBlock(store, url, "new") is FocusBlockResult.Success)
        } finally { server.stop(0) }
        val saved = Json.decodeFromString<ZoneStoreState>(file.readText())
        assertEquals(DeliveryConnection(url, "new"), saved.deliveryConnection())
        assertEquals("New", saved.zones.single().name)
        assertEquals(fresh, saved.serverResponse)
        assertTrue(saved.outbox.isEmpty())
        assertTrue("arrival" in saved.completedIds)
        assertTrue(store.beginServerRequest() > saved.serverRequestSequence)
    }

    @Test fun localZoneResolvesInsidePresenceAndExitTimestamps() {
        val home = Zone("home", "Home", GeoPoint(0.0, 0.0), 150f, "home")
        val office = Zone("office", "Office", GeoPoint(0.0, 0.0), 150f, "office")
        fun local(homeState: ZonePresence, officeState: ZonePresence): String = localZone(ZoneStoreState(
            zones = listOf(home, office),
            snapshot = ZoneSnapshot(mapOf("home" to homeState, "office" to officeState)),
        ))
        assertEquals("home", local(ZonePresence(true, 100, "ENTER"), ZonePresence(false, 200, "EXIT")))
        assertEquals("elsewhere", local(ZonePresence(false, 200, "EXIT"), ZonePresence(true, 100, "ENTER")))
        assertEquals("home", local(ZonePresence(true, 200, "ENTER"), ZonePresence(true, 100, "ENTER")))
        assertEquals("office", local(ZonePresence(true, 100, "ENTER"), ZonePresence(true, 200, "ENTER")))
        assertEquals("elsewhere", local(ZonePresence(false, 100, "EXIT"), ZonePresence(false, 200, "EXIT")))
    }

    @Test fun malformedServerStatusShapesDecodeAsUnknown() {
        for (payload in listOf(
            "{}",
            "{\"state\":null}",
            "{\"state\":[]}",
            "{\"state\":{\"office\":null}}",
            "{\"state\":{\"office\":[]}}",
            "{\"state\":{\"office\":{\"inside\":[]}}}",
            "{\"lunch\":null}",
            "{\"lunch\":[]}",
            "{\"lunch\":{\"taken\":{},\"end\":[]}}",
        )) {
            val status = ServerStatus.from(Json.parseToJsonElement(payload).jsonObject)
            assertNull(payload, status.officeInside)
            assertNull(payload, status.lunchTaken)
            assertNull(payload, status.lunchEnd)
            assertEquals("unknown", status.officePresence)
            assertEquals("unknown", status.lunchStatus)
        }
        val missing = ServerStatus.from(null)
        assertNull(missing.officeInside)
        assertNull(missing.lunchTaken)
        assertNull(missing.lunchEnd)
        val partial = ServerStatus.from(Json.parseToJsonElement(
            "{\"state\":{\"office\":{\"inside\":true}},\"lunch\":{\"taken\":true,\"end\":[]}}"
        ).jsonObject)
        assertEquals(true, partial.officeInside)
        assertEquals(true, partial.lunchTaken)
        assertNull(partial.lunchEnd)
    }

    @Test fun missingConfiguredWindowFallsBackOnlyWhenTheWindowIsAbsent() {
        for (payload in listOf(
            "{}",
            "{\"config\":{}}",
            "{\"config\":{\"office\":{\"name\":\"Office\"}}}",
        )) {
            assertTrue(payload, possibleOfficeDay(Json.parseToJsonElement(payload).jsonObject, listOf(mondayExit), mondayNow, brisbane))
        }
        for (payload in listOf(
            "{\"config\":null}",
            "{\"config\":[]}",
            "{\"config\":{\"departureWindow\":null}}",
            "{\"config\":{\"departureWindow\":[]}}",
            "{\"config\":{\"departureWindow\":{}}}",
            "{\"config\":{\"departureWindow\":{\"timeZone\":\"Australia/Brisbane\",\"start\":\"07:00\"}}}",
            "{\"config\":{\"departureWindow\":{\"timeZone\":\"Australia/Brisbane\",\"start\":[],\"end\":\"09:00\"}}}",
            "{\"config\":{\"departureWindow\":{\"timeZone\":[],\"start\":\"07:00\",\"end\":\"09:00\"}}}",
            "{\"config\":{\"departureWindow\":{\"timeZone\":\"not/a-zone\",\"start\":\"07:00\",\"end\":\"09:00\"}}}",
            "{\"config\":{\"departureWindow\":{\"timeZone\":\"Australia/Brisbane\",\"start\":\"24:00\",\"end\":\"09:00\"}}}",
            "{\"config\":{\"departureWindow\":{\"timeZone\":\"Australia/Brisbane\",\"start\":\"7:00\",\"end\":\"09:00\"}}}",
            "{\"config\":{\"departureWindow\":{\"timeZone\":\"Australia/Brisbane\",\"start\":\"07:00\",\"end\":\"07:00\"}}}",
        )) {
            assertFalse(payload, possibleOfficeDay(Json.parseToJsonElement(payload).jsonObject, listOf(mondayExit), mondayNow, brisbane))
        }
    }

    @Test fun dayBoundariesFollowConfiguredZoneAcrossMidnightDstAndSkippedDates() {
        val ny = ZoneId.of("America/New_York")
        val newYorkFoldStart = Instant.parse("2026-11-01T04:00:00Z")
        val newYorkFold = officeDayDate(newYorkFoldStart, ny)
        assertEquals(LocalDate.of(2026, 11, 1), newYorkFold.date)
        assertEquals(Instant.parse("2026-11-02T05:00:00Z"), newYorkFold.nextBoundary)
        assertEquals(Duration.ofHours(25), Duration.between(newYorkFoldStart, newYorkFold.nextBoundary))

        val santiago = ZoneId.of("America/Santiago")
        val santiagoFoldStart = Instant.parse("2024-04-06T03:00:00Z")
        val santiagoFold = officeDayDate(santiagoFoldStart, santiago)
        assertEquals(LocalDate.of(2024, 4, 6), santiagoFold.date)
        assertEquals(Instant.parse("2024-04-07T04:00:00Z"), santiagoFold.nextBoundary)
        assertEquals(Duration.ofHours(25), Duration.between(santiagoFoldStart, santiagoFold.nextBoundary))

        val santiagoGapStart = Instant.parse("2024-09-08T04:00:00Z")
        val santiagoGap = officeDayDate(santiagoGapStart, santiago)
        assertEquals(LocalDate.of(2024, 9, 8), santiagoGap.date)
        assertEquals(Instant.parse("2024-09-09T03:00:00Z"), santiagoGap.nextBoundary)
        assertEquals(Duration.ofHours(23), Duration.between(santiagoGapStart, santiagoGap.nextBoundary))
        val beforeGap = officeDayDate(Instant.parse("2024-09-07T15:00:00Z"), santiago)
        assertEquals(LocalDate.of(2024, 9, 7), beforeGap.date)
        assertEquals(Instant.parse("2024-09-08T04:00:00Z"), beforeGap.nextBoundary)

        val apia = ZoneId.of("Pacific/Apia")
        val skipped = officeDayDate(Instant.parse("2011-12-29T15:00:00Z"), apia)
        assertEquals(LocalDate.of(2011, 12, 29), skipped.date)
        assertEquals(Instant.parse("2011-12-30T10:00:00Z"), skipped.nextBoundary)
    }

    @Test fun clockWaitsForTheConfiguredZonesFullFoldDay() = runBlocking {
        val ny = ZoneId.of("America/New_York")
        var now = Instant.parse("2026-11-01T04:00:00Z")
        val delays = mutableListOf<Long>()
        val emitted = officeDayClock(ny, { now }) { delayMillis ->
            delays += delayMillis
            assertEquals(25L * 60 * 60 * 1000, delayMillis)
            now = now.plusMillis(delayMillis)
        }.take(2).toList()
        assertEquals(listOf(Instant.parse("2026-11-01T04:00:00Z"), Instant.parse("2026-11-02T05:00:00Z")), emitted)
        assertEquals(listOf(25L * 60 * 60 * 1000), delays)
    }

    @Test fun malformedConfiguredTimeZonesKeepTheSnapshotUnknownInsteadOfCrashing() {
        val now = Instant.parse("2026-12-14T00:00:00Z")
        for (payload in listOf(
            "{\"config\":{\"departureWindow\":{\"timeZone\":\"not/a-zone\"}},\"state\":{\"phase\":\"work\"}}",
            "{\"config\":{\"departureWindow\":[]},\"state\":{\"phase\":\"work\"}}",
            "{\"config\":{\"departureWindow\":{\"timeZone\":[]}},\"state\":{\"phase\":\"work\"}}",
        )) {
            val response = Json.parseToJsonElement(payload).jsonObject
            val state = ZoneStoreState(serverResponse = response, serverResponseDate = "2026-12-14")
            assertNull(payload, currentServerResponse(state, now))
        }
        val malformedTimes = Json.parseToJsonElement(
            "{\"config\":{\"departureWindow\":{\"start\":\"bad\",\"end\":\"bad\",\"timeZone\":\"UTC\"}},\"state\":{\"phase\":\"work\"}}"
        ).jsonObject
        val busy = ZoneStoreState(serverResponse = malformedTimes, serverResponseDate = "2026-12-14")
        assertEquals(malformedTimes, currentServerResponse(busy, now))
        assertEquals(ZoneId.systemDefault(), serverTimeZone(null))
        assertEquals(ZoneId.systemDefault(), serverTimeZone(Json.parseToJsonElement("{\"config\":{}}").jsonObject))
    }

    @Test fun lunchDurationClampsSafelyAtIntBoundaries() {
        assertEquals(LunchDuration.DEFAULT_MINUTES, LunchDuration.stepped(Int.MAX_VALUE, 1))
        assertEquals(LunchDuration.DEFAULT_MINUTES, LunchDuration.stepped(LunchDuration.DEFAULT_MINUTES, Int.MAX_VALUE))
        assertEquals(LunchDuration.MIN_MINUTES, LunchDuration.stepped(Int.MIN_VALUE, -1))
        assertEquals(LunchDuration.MIN_MINUTES, LunchDuration.stepped(LunchDuration.MIN_MINUTES, Int.MIN_VALUE))
        assertEquals(60, LunchDuration.stepped(75, -1))
        assertEquals(90, LunchDuration.stepped(75, 1))
        assertEquals("-1h 15m", LunchDuration.label(-75))
        assertEquals("-1h", LunchDuration.label(-60))
        assertEquals("0m", LunchDuration.label(0))
        assertEquals("2h", LunchDuration.label(120))
    }
}
