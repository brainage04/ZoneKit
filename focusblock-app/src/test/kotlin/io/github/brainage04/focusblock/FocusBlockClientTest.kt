package io.github.brainage04.focusblock

import com.sun.net.httpserver.HttpServer
import io.github.brainage04.zonekit.ZoneEventDto
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class FocusBlockClientTest {
    @Test fun contractMethodsBodiesAndAuth() {
        val requests = CopyOnWriteArrayList<Triple<String, String, String>>()
        val authorizations = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            authorizations.add(exchange.requestHeaders.getFirst("Authorization").orEmpty())
            requests.add(Triple(exchange.requestMethod, exchange.requestURI.path, exchange.requestBody.bufferedReader().use { it.readText() }))
            val body = "{\"ok\":true,\"state\":{\"phase\":\"work\"}}".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong()); exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val client = FocusBlockClient("http://127.0.0.1:${server.address.port}", "test-token")
            assertTrue(client.state() is FocusBlockResult.Success)
            assertTrue(client.lunch() is FocusBlockResult.Success)
            assertTrue(client.resume() is FocusBlockResult.Success)
            assertTrue(client.zoneEvent(ZoneEventDto("event-id", "office", "enter", 1234)) is FocusBlockResult.Success)
            assertEquals(List(4) { "Bearer test-token" }, authorizations.toList())
            assertEquals(listOf("GET", "POST", "POST", "POST"), requests.map { it.first })
            assertEquals(listOf("/v1/state", "/v1/lunch", "/v1/resume", "/v1/zone-events"), requests.map { it.second })
            assertEquals("", requests[0].third)
            assertEquals(90, Json.parseToJsonElement(requests[1].third).jsonObject.getValue("minutes").jsonPrimitive.int)
            assertEquals(buildJsonObject { }, Json.parseToJsonElement(requests[2].third))
            val event = Json.parseToJsonElement(requests[3].third).jsonObject
            assertEquals("event-id", event.getValue("id").jsonPrimitive.content)
            assertEquals("office", event.getValue("zone").jsonPrimitive.content)
            assertEquals("enter", event.getValue("transition").jsonPrimitive.content)
            assertEquals(1234L, event.getValue("occurredAt").jsonPrimitive.long)
        } finally { server.stop(0) }
    }
    @Test(expected = IllegalArgumentException::class)
    fun publicTailnetApexCannotReceiveACleartextToken() {
        FocusBlockClient("http://ts.net", "test-token")
    }
    @Test fun refusalIncludesServerErrorAndServerFailuresRetry() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val status = AtomicInteger(409)
        server.createContext("/") { exchange ->
            val body = "{\"ok\":false,\"error\":\"lunch has already been taken today\"}".toByteArray()
            exchange.sendResponseHeaders(status.get(), body.size.toLong()); exchange.responseBody.use { it.write(body) }
        }
        server.start()
        val client = FocusBlockClient("http://127.0.0.1:${server.address.port}", "test-token")
        try {
            assertEquals(FocusBlockResult.Refused("lunch has already been taken today", 409), client.lunch())
            status.set(401)
            assertEquals(FocusBlockResult.Refused("lunch has already been taken today", 401), client.resume())
            status.set(503)
            assertTrue(client.resume() is FocusBlockResult.Retryable)
        } finally { server.stop(0) }
        assertTrue(client.state() is FocusBlockResult.Retryable)
    }
}
