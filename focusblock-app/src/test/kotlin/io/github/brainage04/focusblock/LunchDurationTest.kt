package io.github.brainage04.focusblock

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class LunchDurationTest {
    @Test fun lunchDefaultsToNinetyMinutesAndNeverGoesBelowThirty() {
        assertEquals(90, LunchDuration.DEFAULT_MINUTES)
        assertEquals(30, LunchDuration.MIN_MINUTES)
        var minutes = LunchDuration.DEFAULT_MINUTES
        val offered = mutableListOf(minutes)
        repeat(10) { minutes = LunchDuration.stepped(minutes, -1); offered += minutes }
        assertEquals(listOf(90, 75, 60, 45, 30, 30, 30, 30, 30, 30, 30), offered)
        assertEquals(90, LunchDuration.stepped(90, 1))
        assertEquals(45, LunchDuration.stepped(30, 1))
    }

    @Test fun labelsReadAsHoursAndMinutes() {
        assertEquals("1h 30m", LunchDuration.label(90))
        assertEquals("1h 15m", LunchDuration.label(75))
        assertEquals("1h", LunchDuration.label(60))
        assertEquals("45m", LunchDuration.label(45))
        assertEquals("30m", LunchDuration.label(30))
    }

    private fun lunchBodies(vararg minutes: Int?): List<JsonObject> {
        val bodies = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            bodies.add(exchange.requestBody.bufferedReader().use { it.readText() })
            val reply = "{\"ok\":true}".toByteArray()
            exchange.sendResponseHeaders(200, reply.size.toLong()); exchange.responseBody.use { it.write(reply) }
        }
        server.start()
        try {
            val client = FocusBlockClient("http://127.0.0.1:${server.address.port}", "test-token")
            for (value in minutes) {
                assertTrue(if (value == null) client.lunch() is FocusBlockResult.Success else client.lunch(value) is FocusBlockResult.Success)
            }
        } finally { server.stop(0) }
        return bodies.map { Json.parseToJsonElement(it).jsonObject }
    }

    @Test fun postV1LunchSendsTheDefaultAndTheChosenMinutesExactly() {
        val bodies = lunchBodies(null, 30, 45)
        assertEquals(listOf(buildJsonObject { put("minutes", 90) }, buildJsonObject { put("minutes", 30) }, buildJsonObject { put("minutes", 45) }), bodies)
    }

    @Test fun lunchBelowThirtyMinutesIsRejectedBeforeAnyRequest() {
        for (minutes in listOf(29, 0, -15)) {
            val client = FocusBlockClient("http://127.0.0.1:1", "test-token")
            assertThrows(minutes.toString(), IllegalArgumentException::class.java) { client.lunch(minutes) }
        }
    }
}
