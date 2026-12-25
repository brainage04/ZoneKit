package io.github.brainage04.zonekit.android

import com.sun.net.httpserver.HttpServer
import io.github.brainage04.zonekit.*
import java.io.File
import java.net.InetSocketAddress
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RoundThreeDeliveryTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun configured() = ZoneFileStore(File(temporary.root, "zones.json")).also { store ->
        store.update { it.copy(webhookEnabled = true, zones = listOf(Zone("home", "Home", GeoPoint(0.0, 0.0), 150f, "home"))) }
        store.recordManual(ZoneTransition("home", ZoneTransition.Type.EXIT, Instant.ofEpochMilli(123), "pending"))
    }

    @Test fun blankCredentialsKeepEventsQueuedWithoutSchedulingOrRetrying() {
        val store = configured()
        assertFalse(store.deliveryNeeded())
        assertTrue(OutboxDrainer(store).drain())
        assertEquals(listOf("pending"), store.read().outbox.map { it.id })
        store.update { it.copy(serverUrl = "http://127.0.0.1") }
        assertFalse(store.deliveryNeeded())
        store.update { it.copy(serverUrl = "", token = "test-token") }
        assertFalse(store.deliveryNeeded())
        store.update { it.copy(serverUrl = "http://127.0.0.1") }
        assertTrue(store.deliveryNeeded())
    }

    @Test fun authenticationFailuresWaitLongerWhileServerFailuresUseTheBoundedDelay() {
        val status = AtomicInteger(401)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            val bytes = "{\"ok\":false,\"error\":\"wrong token\"}".toByteArray()
            exchange.sendResponseHeaders(status.get(), bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val store = configured()
            store.update { it.copy(serverUrl = "http://127.0.0.1:${server.address.port}", token = "wrong") }
            assertFalse(OutboxDrainer(store).drain())
            val authDelay = store.read().deliveryRetryDelaySeconds
            assertEquals(AUTHENTICATION_RETRY_SECONDS, authDelay)
            assertEquals(900L, outboxDelaySeconds(true, authDelay))
            assertEquals(900L, outboxDelaySeconds(false, authDelay))
            status.set(503)
            assertFalse(OutboxDrainer(store).drain())
            assertEquals(DELIVERY_RETRY_SECONDS, store.read().deliveryRetryDelaySeconds)
            assertEquals(30L, outboxDelaySeconds(true, store.read().deliveryRetryDelaySeconds))
            assertEquals(listOf("pending"), store.read().outbox.map { it.id })
        } finally { server.stop(0) }
    }

    @Test fun staleCompletionAndRejectionCannotAlterTheNewConnectionsQueueOrStatus() {
        val store = configured()
        store.update { it.copy(serverUrl = "http://server-a", token = "a") }
        val oldConnection = store.read().deliveryConnection()
        val oldStarted = store.beginServerRequest()
        val latest = buildJsonObject { put("ok", true); put("source", "b") }
        store.update { it.copy(serverUrl = "http://server-b", token = "b", serverResponse = latest, deliveryStatus = "B ready") }
        val before = store.read()
        store.complete("pending", oldConnection, "Delivered", buildJsonObject { put("ok", true); put("source", "a") }, oldStarted)
        assertEquals(before, store.read())
        store.complete("pending", oldConnection, "Rejected: wrong server", requestStarted = oldStarted)
        assertEquals(before, store.read())
        store.complete("pending", store.read().deliveryConnection(), "Delivered", latest, store.beginServerRequest())
        assertTrue(store.read().outbox.isEmpty())
        assertTrue("pending" in store.read().completedIds)
    }

    @Test fun registrationRecoveryUsesTheBoundedExponentialDelay() {
        assertEquals(0L, registrationDelaySeconds(false))
        assertEquals(listOf(30L, 60L, 120L, 240L, 300L, 300L), (1..6).map { registrationDelaySeconds(true, it) })
    }

    @Test fun changedCredentialsResetAuthenticationDelayBeforeSchedulingDelivery() {
        val store = configured()
        store.update { it.copy(serverUrl = "http://server", token = "old") }
        store.update { it.copy(deliveryRetryDelaySeconds = AUTHENTICATION_RETRY_SECONDS) }
        assertEquals(AUTHENTICATION_RETRY_SECONDS, store.read().deliveryRetryDelaySeconds)
        store.update { it.copy(token = "new") }
        assertEquals(0L, outboxDelaySeconds(false, store.read().deliveryRetryDelaySeconds))
        store.update { it.copy(deliveryRetryDelaySeconds = AUTHENTICATION_RETRY_SECONDS) }
        store.update { it.copy(serverUrl = "http://new-server") }
        assertEquals(0L, outboxDelaySeconds(false, store.read().deliveryRetryDelaySeconds))
    }
}
