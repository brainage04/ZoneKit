package io.github.brainage04.focusblock

import com.sun.net.httpserver.HttpServer
import io.github.brainage04.zonekit.*
import io.github.brainage04.zonekit.android.*
import java.io.File
import java.net.InetSocketAddress
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RoundTwoStatusTest {
    @get:Rule val temporary = TemporaryFolder()
    private val now = Instant.parse("2026-12-14T00:00:00Z")
    private val exit = ZoneEventDto("exit", "home", "exit", Instant.parse("2026-12-13T23:30:00Z").toEpochMilli())
    private val config = "{\"office\":{\"name\":\"Office\",\"latitude\":0,\"longitude\":0,\"radiusMetres\":150},\"departureWindow\":{\"start\":\"09:00\",\"end\":\"10:00\",\"timeZone\":\"Australia/Brisbane\"}}"
    @Test fun coldOfflineStartUsesPersistedServerWindow() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val bytes = "{\"ok\":true,\"config\":$config}".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val file = File(temporary.root, "zones.json")
        try {
            assertTrue(connectFocusBlock(ZoneStore.get(file), "http://127.0.0.1:${server.address.port}", "test-token") is FocusBlockResult.Success)
        } finally { server.stop(0) }
        val response = Json.decodeFromString<ZoneStoreState>(file.readText()).serverResponse
        assertNotNull(response)
        assertTrue(possibleOfficeDay(response, listOf(exit), now))
        assertFalse(possibleOfficeDay(null, listOf(exit), now, ZoneId.of("Australia/Brisbane")))
        val defaultExit = exit.copy(occurredAt = Instant.parse("2026-12-13T21:30:00Z").toEpochMilli())
        assertTrue(possibleOfficeDay(null, listOf(defaultExit), now, ZoneId.of("Australia/Brisbane")))
    }
    @Test fun malformedDepartureWindowsAreUnknownRatherThanCrashing() {
        for (window in listOf("{}", "{\"start\":\"bad\",\"end\":\"10:00\",\"timeZone\":\"Australia/Brisbane\"}",
            "{\"start\":\"10:00\",\"end\":\"09:00\",\"timeZone\":\"Australia/Brisbane\"}",
            "{\"start\":\"09:00\",\"end\":\"10:00\",\"timeZone\":\"not/a-zone\"}", "[]", "null")) {
            val response = Json.parseToJsonElement("{\"config\":{\"departureWindow\":$window}}").jsonObject
            assertFalse(possibleOfficeDay(response, listOf(exit), now))
        }
    }
    @Test fun acknowledgedManualCorrectionUpdatesDisplayedOfficeAndPhase() {
        val file = File(temporary.root, "manual.json")
        val store = ZoneStore.get(file)
        val previous = Json.parseToJsonElement("{\"state\":{\"office\":{\"inside\":false},\"phase\":\"away\"}}").jsonObject
        assertEquals("outside", ServerStatus.from(previous).officePresence)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val bytes = "{\"ok\":true,\"config\":$config,\"state\":{\"office\":{\"inside\":true},\"phase\":\"work\"}}".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            store.update { it.copy(serverUrl = "http://127.0.0.1:${server.address.port}", token = "test-token", webhookEnabled = true,
                zones = listOf(Zone("office", "Office", GeoPoint(0.0, 0.0), 150f, "office"))) }
            store.recordManual(ZoneTransition("office", ZoneTransition.Type.ENTER, now, "manual"))
            assertTrue(OutboxDrainer(store).drain())
            val displayed = store.states.value.serverResponse
            assertEquals("inside", ServerStatus.from(displayed).officePresence)
            assertEquals("work", displayed!!.getValue("state").jsonObject.getValue("phase").jsonPrimitive.content)
            assertTrue(store.states.value.outbox.isEmpty())
        } finally { server.stop(0) }
    }
    @Test fun tailnetDevicesMayUseHttpAndOthersHttps() {
        for (url in listOf("http://device.example.ts.net:8787", "http://DEVICE.EXAMPLE.TS.NET", "http://device.example.ts.net.", "https://example.com"))
            FocusBlockClient(url, "test-token")
    }
    @Test fun publicTailnetApexWithTrailingDotCannotReceiveCleartextToken() {
        for (host in listOf("ts.net", "ts.net.", "TS.NET.", "example.com", "evil-ts.net", "ts.net.example.com", "127.0.0.1.example.com")) {
            try { FocusBlockClient("http://$host", "test-token"); fail("Public apex must be rejected") }
            catch (expected: IllegalArgumentException) { assertTrue(expected.message!!.contains("tailnet device")) }
        }
    }
    @Test fun poorOrMissingHomeAccuracyIsRejectedAtTheBoundary() {
        assertTrue(acceptableHomeAccuracy(100f))
        assertFalse(acceptableHomeAccuracy(100.1f))
        assertFalse(acceptableHomeAccuracy(Float.NaN))
        assertFalse(acceptableHomeAccuracy(-1f))
    }
}
