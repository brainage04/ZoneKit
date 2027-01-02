package io.github.brainage04.zonekit.android

import com.sun.net.httpserver.HttpServer
import io.github.brainage04.zonekit.*
import java.io.File
import java.net.InetSocketAddress
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OutboxDrainerTest {
    @get:Rule val temporary = TemporaryFolder()
    @Test fun replacedWorkerDoesNotAcknowledgeAnInFlightRequest() {
        val stopped = AtomicBoolean(false)
        val attempts = AtomicInteger()
        val ids = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val event = Json.parseToJsonElement(exchange.requestBody.bufferedReader().use { it.readText() }).jsonObject
            ids.add(event.getValue("id").jsonPrimitive.content)
            if (attempts.incrementAndGet() == 1) stopped.set(true)
            val bytes = "{\"ok\":true}".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val store = ZoneFileStore(File(temporary.root, "cancelled.json"))
            store.update { it.copy(webhookEnabled = true, serverUrl = "http://127.0.0.1:${server.address.port}", token = "test-token",
                zones = listOf(Zone("home", "Home", GeoPoint(0.0, 0.0), 150f, "home"))) }
            store.recordManual(ZoneTransition("home", ZoneTransition.Type.EXIT, Instant.ofEpochMilli(123), "cancelled"))
            assertFalse(OutboxDrainer(store).drain { stopped.get() })
            assertEquals(listOf("cancelled"), store.read().outbox.map { it.id })
            stopped.set(false)
            assertTrue(OutboxDrainer(store).drain { stopped.get() })
            assertEquals(listOf("cancelled", "cancelled"), ids)
            assertTrue(store.read().outbox.isEmpty())
        } finally { server.stop(0) }
    }
    @Test fun lateFailureCannotRearmBackoffAfterAnotherWorkerDeliveredTheEvent() {
        val store = ZoneFileStore(File(temporary.root, "overlap.json"))
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            store.complete("first", store.read().deliveryConnection(), "Delivered", requestStarted = store.beginServerRequest())
            exchange.sendResponseHeaders(503, -1)
            exchange.close()
        }
        server.start()
        try {
            store.update { it.copy(webhookEnabled = true, serverUrl = "http://127.0.0.1:${server.address.port}", token = "test-token",
                zones = listOf(Zone("home", "Home", GeoPoint(0.0, 0.0), 150f, "home"))) }
            store.recordManual(ZoneTransition("home", ZoneTransition.Type.EXIT, Instant.ofEpochMilli(123), "first"))
            assertTrue(OutboxDrainer(store).drain())
            assertEquals("Delivered", store.read().deliveryStatus)
            assertEquals(0, store.read().deliveryFailures)
            assertTrue(store.read().outbox.isEmpty())
        } finally { server.stop(0) }
    }

    @Test fun onlyBadEventIsDroppedAndTokenRepairReplaysTheEntireQueueInOrder() {
        val status = AtomicInteger(401)
        val sent = CopyOnWriteArrayList<Pair<String, String>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val event = Json.parseToJsonElement(exchange.requestBody.bufferedReader().use { it.readText() }).jsonObject
            sent.add(event.getValue("id").jsonPrimitive.content to exchange.requestHeaders.getFirst("Authorization").orEmpty())
            val bytes = (if (status.get() == 200) "{\"ok\":true}" else "{\"ok\":false,\"error\":\"request refused\"}").toByteArray()
            exchange.sendResponseHeaders(status.get(), bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val file = File(temporary.root, "zones.json")
            val store = ZoneFileStore(file)
            store.update { it.copy(webhookEnabled = true, serverUrl = "http://127.0.0.1:${server.address.port}", token = "wrong",
                zones = listOf(Zone("home", "Home", GeoPoint(0.0, 0.0), 150f, "home"))) }
            val event = ZoneTransition("home", ZoneTransition.Type.EXIT, Instant.ofEpochMilli(123), "first")
            store.recordManual(event); store.recordManual(event.copy(id = "second", occurredAt = event.occurredAt.plusSeconds(1)))
            for (code in listOf(401, 403, 404, 408, 429, 302, 503)) {
                status.set(code)
                assertFalse(OutboxDrainer(store).drain())
                assertEquals(listOf("first", "second"), ZoneFileStore(file).read().outbox.map { it.id })
                if (code == 401) assertTrue(store.read().deliveryStatus.contains("token rejected"))
            }
            assertEquals(List(7) { "first" }, sent.map { it.first })
            store.update { it.copy(token = "repaired") }; status.set(200)
            assertTrue(OutboxDrainer(store).drain())
            assertEquals(listOf("first" to "Bearer repaired", "second" to "Bearer repaired"), sent.takeLast(2))
            assertTrue(ZoneFileStore(file).read().outbox.isEmpty())
            store.recordManual(event.copy(id = "bad")); status.set(400)
            assertTrue(OutboxDrainer(store).drain())
            assertTrue(store.read().outbox.isEmpty())
            assertEquals("Rejected: request refused", store.read().deliveryStatus)
        } finally { server.stop(0) }
    }
}
