package io.github.brainage04.zonekit.android

import com.sun.net.httpserver.HttpServer
import io.github.brainage04.zonekit.ZoneEventDto
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class WebhookEmitterTest {
    private data class Request(val method: String, val auth: String, val contentType: String, val body: String)
    @Test fun deliveryOutcomesAndNoRedirectedCredentials() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val status = AtomicInteger(200)
        val body = AtomicReference("{\"ok\":true}")
        val requests = CopyOnWriteArrayList<Request>()
        val redirected = AtomicInteger()
        server.createContext("/v1/zone-events") { exchange ->
            requests.add(Request(exchange.requestMethod, exchange.requestHeaders.getFirst("Authorization").orEmpty(),
                exchange.requestHeaders.getFirst("Content-Type").orEmpty(), exchange.requestBody.bufferedReader().use { it.readText() }))
            exchange.responseHeaders.set("Location", "/redirect")
            val bytes = body.get().toByteArray()
            exchange.sendResponseHeaders(status.get(), bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
        }
        server.createContext("/redirect") { exchange -> redirected.incrementAndGet(); exchange.sendResponseHeaders(200, -1); exchange.close() }
        server.start()
        val emitter = WebhookEmitter("http://127.0.0.1:${server.address.port}", "secret-test")
        val event = ZoneEventDto("id", "home", "exit", 123)
        try {
            assertTrue(emitter.emit(event) is HttpResult.Delivered)
            status.set(400); body.set("{\"error\":\"bad event\"}")
            assertEquals(HttpResult.Rejected(400, "bad event"), emitter.emit(event))
            for (code in listOf(401, 403, 404, 408, 429, 302, 503)) {
                status.set(code)
                assertTrue("HTTP $code must retain the event", emitter.emit(event) is HttpResult.Retryable)
            }
            assertEquals(0, redirected.get())
            status.set(200); body.set("not json")
            assertTrue(emitter.emit(event) is HttpResult.Retryable)
            for (request in requests) {
                assertEquals("POST", request.method)
                assertEquals("Bearer secret-test", request.auth)
                assertEquals("application/json", request.contentType)
                val sent = Json.parseToJsonElement(request.body).jsonObject
                assertEquals("id", sent.getValue("id").jsonPrimitive.content)
                assertEquals("home", sent.getValue("zone").jsonPrimitive.content)
                assertEquals("exit", sent.getValue("transition").jsonPrimitive.content)
                assertEquals(123L, sent.getValue("occurredAt").jsonPrimitive.long)
            }
        } finally { server.stop(0) }
        assertTrue(emitter.emit(event) is HttpResult.Retryable)
    }
    @Test(expected = IllegalArgumentException::class) fun rejectsNonHttpUrl() { WebhookEmitter("file:///tmp/token", "secret-test") }
    @Test(expected = IllegalArgumentException::class) fun requiresToken() { WebhookEmitter("http://127.0.0.1", "") }
}
