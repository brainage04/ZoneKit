package io.github.brainage04.focusblock

import com.sun.net.httpserver.HttpServer
import io.github.brainage04.zonekit.*
import io.github.brainage04.zonekit.android.*
import java.io.File
import java.net.InetSocketAddress
import java.time.*
import java.util.concurrent.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.*
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RoundThreeStatusTest {
    private val requestTimeoutSeconds = 5L
    @get:Rule val temporary = TemporaryFolder()
    private val home = Zone("home", "Home", GeoPoint(0.0, 0.0), 150f, "home")
    private val office = home.copy(id = "office", name = "Office", kind = "office")
    private fun response(start: String, lunch: Boolean) = Json.parseToJsonElement("""
        {"ok":true,"config":{"office":{"name":"Office","latitude":0,"longitude":0,"radiusMetres":150},
        "departureWindow":{"start":"$start","end":"10:00","timeZone":"Australia/Brisbane"}},
        "state":{"office":{"inside":true},"phase":"work"},"lunch":{"taken":$lunch,"end":null}}
    """).jsonObject
    private fun configured(file: File) = ZoneStore.get(file).also { store ->
        store.update { it.copy(zones = listOf(home, office), webhookEnabled = true) }
    }

    @Test fun newerHomeWinsAfterPersistedSnapshotRestoreWithoutAnOfficeExit() {
        val file = File(temporary.root, "presence.json")
        val store = configured(file)
        val morning = Instant.parse("2026-12-14T08:00:00Z")
        store.record(listOf(ZoneTransition("office", ZoneTransition.Type.ENTER, morning, "office")))
        store.record(listOf(ZoneTransition("home", ZoneTransition.Type.ENTER, morning.plusSeconds(36000), "home")))
        val restored = Json.decodeFromString<ZoneStoreState>(file.readText())
        assertTrue(restored.snapshot.zones.values.all { it.inside })
        assertEquals("home", localZone(restored))
        store.record(listOf(ZoneTransition("home", ZoneTransition.Type.EXIT, morning.plusSeconds(36600), "home-exit")))
        assertEquals("elsewhere", localZone(Json.decodeFromString<ZoneStoreState>(file.readText())))
        store.record(listOf(ZoneTransition("office", ZoneTransition.Type.ENTER, morning.plusSeconds(37200), "office-again")))
        assertEquals("office", localZone(Json.decodeFromString<ZoneStoreState>(file.readText())))
    }

    @Test fun permissionObservationPersistsInvalidationBeforeAnyWorkerCanBeScheduled() {
        val file = File(temporary.root, "permissions.json")
        val store = configured(file)
        store.update { it.copy(registeredConfiguration = it.registrationConfiguration()) }
        assertFalse(observeRegistrationPermissions(store, hasPermissions = true))
        assertFalse(observeRegistrationPermissions(store, hasPermissions = false))
        val recreated = Json.decodeFromString<ZoneStoreState>(file.readText())
        assertTrue(recreated.needsRegistration())
        assertTrue(recreated.registrationInvalidated)
        assertEquals("Fine and background location permissions required", recreated.registrationStatus)
        assertEquals(listOf(home, office), recreated.registrationConfiguration().zones)
    }

    @Test fun acknowledgementFromPreviousConnectionCannotCompleteTheNewConnectionsEvent() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val deliveredToB = CopyOnWriteArrayList<String>()
        val aResponse = response("07:00", false)
        val bResponse = response("09:00", true)
        val a = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val b = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        a.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            entered.countDown()
            check(release.await(requestTimeoutSeconds, TimeUnit.SECONDS))
            val bytes = aResponse.toString().toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        b.createContext("/") { exchange ->
            if (exchange.requestMethod == "POST") {
                val event = Json.decodeFromString<ZoneEventDto>(exchange.requestBody.bufferedReader().use { it.readText() })
                deliveredToB.add(event.id)
            }
            val bytes = bResponse.toString().toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        val executor = Executors.newSingleThreadExecutor()
        a.start(); b.start()
        try {
            val store = configured(File(temporary.root, "reconnect.json"))
            store.update { it.copy(serverUrl = "http://127.0.0.1:${a.address.port}", token = "a-token") }
            store.recordManual(ZoneTransition("office", ZoneTransition.Type.ENTER, Instant.ofEpochMilli(123), "original-id"))
            val oldDrain = executor.submit<Boolean> { OutboxDrainer(store).drain() }
            assertTrue(entered.await(requestTimeoutSeconds, TimeUnit.SECONDS))
            assertTrue(connectFocusBlock(store, "http://127.0.0.1:${b.address.port}", "b-token") is FocusBlockResult.Success)
            release.countDown()
            assertTrue(oldDrain.get(requestTimeoutSeconds, TimeUnit.SECONDS))
            assertEquals(bResponse, store.read().serverResponse)
            assertEquals(listOf("original-id"), store.read().outbox.map { it.id })
            assertFalse("original-id" in store.read().completedIds)
            assertTrue(OutboxDrainer(store).drain())
            assertEquals(listOf("original-id"), deliveredToB)
            assertTrue(store.read().outbox.isEmpty())
        } finally {
            release.countDown()
            executor.shutdownNow()
            a.stop(0); b.stop(0)
            assertTrue(executor.awaitTermination(requestTimeoutSeconds, TimeUnit.SECONDS))
        }
    }

    @Test fun newerRefreshReplacesOlderAcknowledgementAcrossOfflineRecreation() {
        val file = File(temporary.root, "latest.json")
        val store = configured(file)
        val old = response("09:45", false)
        val latest = response("09:00", true)
        store.recordManual(ZoneTransition("office", ZoneTransition.Type.ENTER, Instant.ofEpochMilli(123), "manual"))
        store.complete("manual", store.read().deliveryConnection(), "Delivered", old, store.beginServerRequest())
        val started = store.beginServerRequest()
        store.update { applyServerResponse(it, latest, started) }
        val offline = Json.decodeFromString<ZoneStoreState>(file.readText()).serverResponse
        assertEquals(latest, offline)
        assertEquals("taken", ServerStatus.from(offline).lunchStatus)
        val exit = ZoneEventDto("exit", "home", "exit", Instant.parse("2026-12-13T23:30:00Z").toEpochMilli())
        assertTrue(possibleOfficeDay(offline, listOf(exit), Instant.parse("2026-12-14T00:00:00Z")))
        assertFalse(possibleOfficeDay(old, listOf(exit), Instant.parse("2026-12-14T00:00:00Z")))
    }

    @Test fun applyingServerStateUpdatesTheSameSnapshotObservedForManualAcknowledgements() {
        val state = ZoneStoreState(zones = listOf(home), serverResponse = response("07:00", false))
        val acknowledgement = response("09:00", true)
        val updated = applyServerResponse(state, acknowledgement, 1)
        assertEquals("inside", ServerStatus.from(updated.serverResponse).officePresence)
        assertEquals("taken", ServerStatus.from(updated.serverResponse).lunchStatus)
        assertEquals(listOf(home, office), updated.zones)
        assertEquals(acknowledgement, updated.serverResponse)
    }

    @Test fun unchangedPendingDepartureExpiresAtTheConfiguredLocalDateBoundary() {
        val response = response("09:00", false)
        val zone = requireNotNull(serverTimeZone(response))
        val before = Instant.parse("2026-12-14T13:59:59Z")
        val day = officeDayDate(before, zone)
        assertEquals(LocalDate.of(2026, 12, 14), day.date)
        assertEquals(Instant.parse("2026-12-14T14:00:00Z"), day.nextBoundary)
        val pending = listOf(ZoneEventDto("exit", "home", "exit", Instant.parse("2026-12-13T23:30:00Z").toEpochMilli()))
        assertTrue(possibleOfficeDay(response, pending, before))
        val tomorrow = officeDayDate(day.nextBoundary, zone)
        assertNotEquals(day.date, tomorrow.date)
        assertFalse(possibleOfficeDay(response, pending, day.nextBoundary))
    }

    @Test fun nextDateBoundaryUsesTheConfiguredTimeZonesDayLength() {
        val zone = ZoneId.of("America/New_York")
        val now = Instant.parse("2026-03-08T05:00:00Z")
        assertEquals(Duration.ofHours(23), Duration.between(now, officeDayDate(now, zone).nextBoundary))
    }

    @Test fun activeDateClockExpiresTheEstimateAndRestartsFromTheCurrentDateOnResume() = runBlocking {
        val response = response("09:00", false)
        val zone = requireNotNull(serverTimeZone(response))
        var now = Instant.parse("2026-12-14T13:59:59Z")
        val pending = listOf(ZoneEventDto("exit", "home", "exit", Instant.parse("2026-12-13T23:30:00Z").toEpochMilli()))
        val estimates = officeDayClock(zone, { now }) { delayMillis ->
            assertEquals(1000L, delayMillis)
            now = now.plusMillis(delayMillis)
        }.take(2).map { officeDayDate(it, zone).date to possibleOfficeDay(response, pending, it) }.toList()
        assertEquals(listOf(LocalDate.of(2026, 12, 14) to true, LocalDate.of(2026, 12, 15) to false), estimates)
        now = Instant.parse("2026-12-16T01:00:00Z")
        val resumed = officeDayClock(zone, { now }) { fail("First emission must not wait") }.first()
        assertEquals(LocalDate.of(2026, 12, 16), officeDayDate(resumed, zone).date)
        assertFalse(possibleOfficeDay(response, pending, resumed))
    }

    @Test fun malformedServerTimeZonesLeaveTheDateEstimateUnknown() {
        for (window in listOf("{}", "[]", "null", "{\"timeZone\":\"not/a-zone\"}")) {
            val malformed = Json.parseToJsonElement("{\"config\":{\"departureWindow\":$window}}").jsonObject
            assertNull(serverTimeZone(malformed))
        }
    }
}
