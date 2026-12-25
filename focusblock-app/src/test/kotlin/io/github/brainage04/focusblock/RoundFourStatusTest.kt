package io.github.brainage04.focusblock

import com.sun.net.httpserver.HttpServer
import io.github.brainage04.zonekit.*
import io.github.brainage04.zonekit.android.*
import java.io.File
import java.net.InetSocketAddress
import java.time.Instant
import java.util.concurrent.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RoundFourStatusTest {
    @get:Rule val temporary = TemporaryFolder()
    private val waitSeconds = 5L
    private val home = Zone("home", "Home", GeoPoint(0.0, 0.0), 150f, "home")
    private val office = home.copy(id = "office", name = "Office", kind = "office")
    private fun response(inside: Boolean, lunch: Boolean = false) = Json.parseToJsonElement("""
        {"ok":true,"config":{"office":{"name":"Office","latitude":0,"longitude":0,"radiusMetres":150},
        "departureWindow":{"start":"07:00","end":"09:00","timeZone":"Australia/Brisbane"}},
        "state":{"office":{"inside":$inside,"day":true},"phase":"work"},"lunch":{"taken":$lunch,"end":null}}
    """).jsonObject
    private fun restored(file: File) = Json.decodeFromString<ZoneStoreState>(file.readText())

    @Test fun delayedEarlierGetCannotOverwriteTheEventAcknowledgement() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val httpThreads = Executors.newCachedThreadPool()
        server.executor = httpThreads
        server.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            val body = if (exchange.requestMethod == "GET") {
                entered.countDown()
                check(release.await(waitSeconds, TimeUnit.SECONDS))
                response(false)
            } else response(true)
            val bytes = body.toString().toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        val clientThread = Executors.newSingleThreadExecutor()
        server.start()
        try {
            val file = File(temporary.root, "ordered.json")
            val store = ZoneStore.get(file)
            store.update { it.copy(serverUrl = "http://127.0.0.1:${server.address.port}", token = "test", webhookEnabled = true, zones = listOf(office)) }
            val oldGet = clientThread.submit<FocusBlockResult> { executeCommand(store) { it.state() } }
            assertTrue(entered.await(waitSeconds, TimeUnit.SECONDS))
            store.recordManual(ZoneTransition("office", ZoneTransition.Type.ENTER, Instant.ofEpochMilli(123), "enter"))
            assertTrue(OutboxDrainer(store).drain())
            val acknowledgedStamp = store.read().serverResponseStarted
            release.countDown()
            assertTrue(oldGet.get(waitSeconds, TimeUnit.SECONDS) is FocusBlockResult.Success)
            assertEquals("inside", ServerStatus.from(restored(file).serverResponse).officePresence)
            assertEquals(acknowledgedStamp, restored(file).serverResponseStarted)
            assertTrue(restored(file).outbox.isEmpty())
        } finally {
            release.countDown()
            server.stop(0)
            clientThread.shutdownNow(); httpThreads.shutdownNow()
            assertTrue(clientThread.awaitTermination(waitSeconds, TimeUnit.SECONDS))
            assertTrue(httpThreads.awaitTermination(waitSeconds, TimeUnit.SECONDS))
        }
    }

    @Test fun offlineMidnightExpiresYesterdayAndAllowsTodaysProvisionalDeparture() {
        val file = File(temporary.root, "midnight.json")
        val store = ZoneStore.get(file)
        val yesterday = Instant.parse("2026-12-14T13:59:59Z")
        val snapshot = response(true, true)
        val started = store.beginServerRequest()
        store.update { applyServerResponse(it, snapshot, started, yesterday).copy(zones = listOf(home, office), webhookEnabled = true) }
        val midnight = Instant.parse("2026-12-14T14:00:00Z")
        val before = currentServerResponse(restored(file), yesterday)
        assertEquals("taken", ServerStatus.from(before).lunchStatus)
        assertEquals(true, before!!.getValue("state").jsonObject.getValue("office").jsonObject.getValue("day").jsonPrimitive.boolean)
        val today = Instant.parse("2026-12-14T21:00:00Z")
        store.recordManual(ZoneTransition("home", ZoneTransition.Type.EXIT, today, "today"))
        for (now in listOf(midnight, today)) {
            val expired = currentServerResponse(restored(file), now)
            assertEquals("unknown", ServerStatus.from(expired).lunchStatus)
            assertNull(expired!!["state"])
            assertEquals(snapshot.getValue("config"), expired.getValue("config"))
        }
        assertTrue(possibleOfficeDay(currentServerResponse(restored(file), today), restored(file).outbox, today))
        assertEquals(listOf(home, office), restored(file).zones)
    }

    @Test fun lunchAndResumePersistTheirAcknowledgementsWithoutAFollowUpGet() {
        for (command in listOf("lunch", "resume")) {
            val requests = CopyOnWriteArrayList<String>()
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/") { exchange ->
                requests.add(exchange.requestMethod + " " + exchange.requestURI.path)
                exchange.requestBody.use { it.readBytes() }
                val bytes = response(false, command == "lunch").toString().toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            val file = File(temporary.root, "$command.json")
            val store = ZoneStore.get(file)
            server.start()
            try {
                store.update { it.copy(serverUrl = "http://127.0.0.1:${server.address.port}", token = "test") }
                val result = executeCommand(store) { if (command == "lunch") it.lunch() else it.resume() }
                assertTrue(result is FocusBlockResult.Success)
                assertEquals(listOf("POST /v1/$command"), requests.toList())
            } finally { server.stop(0) }
            assertEquals(command == "lunch", ServerStatus.from(restored(file).serverResponse).lunchTaken)
            assertTrue(executeCommand(store) { it.state() } is FocusBlockResult.Retryable)
            assertEquals(command == "lunch", ServerStatus.from(restored(file).serverResponse).lunchTaken)
        }
    }

    @Test fun newerOfficeExitDoesNotHideAnInsideHome() {
        val state = ZoneStoreState(zones = listOf(home, office), snapshot = ZoneSnapshot(mapOf(
            "home" to ZonePresence(true, 100, "ENTER"), "office" to ZonePresence(false, 200, "EXIT"))))
        assertEquals("home", localZone(state))
    }
}
