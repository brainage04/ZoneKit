package io.github.brainage04.focusblock

import com.sun.net.httpserver.HttpServer
import io.github.brainage04.zonekit.*
import io.github.brainage04.zonekit.android.*
import java.io.File
import java.net.InetSocketAddress
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ServerStatusTest {
    @get:Rule val temporary = TemporaryFolder()
    private val configuration = "\"config\":{\"office\":{\"name\":\"Office\",\"latitude\":0,\"longitude\":0,\"radiusMetres\":150},\"departureWindow\":{\"start\":\"09:00\",\"end\":\"10:00\",\"timeZone\":\"Australia/Brisbane\"}}"
    @Test fun outsideAndUnknownServerPresenceAndLunchRemainDistinctFromLocalPresence() {
        val store = ZoneStore.get(File(temporary.root, "presence.json"))
        store.update { it.copy(zones = listOf(Zone("office", "Office", GeoPoint(0.0, 0.0), 150f, "office"))) }
        store.recordManual(ZoneTransition("office", ZoneTransition.Type.ENTER, Instant.ofEpochMilli(123), "local"))
        val outside = ServerStatus.from(Json.parseToJsonElement("{\"state\":{\"office\":{\"inside\":false}},\"lunch\":{\"taken\":true,\"end\":1234}}").jsonObject)
        val unknown = ServerStatus.from(Json.parseToJsonElement("{\"state\":{\"office\":{\"inside\":null}},\"lunch\":{\"taken\":false,\"end\":null}}").jsonObject)
        assertNotEquals(store.read().snapshot.zones.getValue("office").inside, outside.officeInside)
        assertNotEquals(store.read().snapshot.zones.getValue("office").inside, unknown.officeInside)
        assertEquals("outside", outside.officePresence)
        assertEquals("unknown", unknown.officePresence)
        assertEquals("taken", outside.lunchStatus)
        assertEquals(1234L, outside.lunchEnd)
        assertEquals("not taken", unknown.lunchStatus)
        assertNull(unknown.lunchEnd)
    }
    @Test fun serverConfiguredWindowDrivesTheProvisionalLabelForPendingDeparturesOnly() {
        val response = Json.parseToJsonElement("{$configuration}").jsonObject
        val exit = ZoneEventDto("exit", "home", "exit", Instant.parse("2026-12-13T23:30:00Z").toEpochMilli())
        val now = Instant.parse("2026-12-14T00:00:00Z")
        assertTrue(possibleOfficeDay(response, listOf(exit), now))
        assertFalse(possibleOfficeDay(response, listOf(exit.copy(transition = "enter")), now))
        assertFalse(possibleOfficeDay(response, listOf(exit.copy(occurredAt = Instant.parse("2026-12-13T21:30:00Z").toEpochMilli())), now))
        assertFalse(possibleOfficeDay(response, listOf(exit), now.plusSeconds(86400)))
    }
    @Test fun saveVerifiesCredentialsBeforeChangingTheConnectionOrAnyPendingEvent() {
        val status = AtomicInteger(401)
        val requests = CopyOnWriteArrayList<Pair<String, String>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            requests.add(exchange.requestURI.path to exchange.requestHeaders.getFirst("Authorization").orEmpty())
            val text = if (status.get() == 200) "{\"ok\":true,$configuration,\"state\":{},\"lunch\":{}}" else "{\"ok\":false,\"error\":\"wrong token\"}"
            val bytes = text.toByteArray()
            exchange.sendResponseHeaders(status.get(), bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val store = ZoneStore.get(File(temporary.root, "zones.json"))
            store.update { it.copy(serverUrl = "http://previous", token = "previous", webhookEnabled = true,
                zones = listOf(Zone("home", "Home", GeoPoint(0.0, 0.0), 150f, "home"))) }
            store.recordManual(ZoneTransition("home", ZoneTransition.Type.EXIT, Instant.ofEpochMilli(123), "pending"))
            val before = store.read()
            val url = "http://127.0.0.1:${server.address.port}"
            assertEquals(FocusBlockResult.Refused("wrong token", 401), connectFocusBlock(store, url, "wrong"))
            assertEquals(before.copy(serverRequestSequence = before.serverRequestSequence + 1), store.read())
            status.set(200)
            assertTrue(connectFocusBlock(store, url, "verified") is FocusBlockResult.Success)
            assertEquals("verified", store.read().token)
            assertEquals(url, store.read().serverUrl)
            assertEquals(before.outbox, store.read().outbox)
            assertEquals(listOf("/v1/state" to "Bearer wrong", "/v1/state" to "Bearer verified"), requests.toList())
        } finally { server.stop(0) }
    }
}
