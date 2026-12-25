package io.github.brainage04.zonekit.android

import com.google.common.util.concurrent.ListenableFuture
import com.sun.net.httpserver.HttpServer
import io.github.brainage04.zonekit.*
import java.io.File
import java.net.InetSocketAddress
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RoundTwoRegressionTest {
    @get:Rule val temporary = TemporaryFolder()
    private val home = Zone("home", "Home", GeoPoint(0.0, 0.0), 150f, "home")
    private val office = home.copy(id = "office", kind = "office")
    private fun store() = ZoneFileStore(File(temporary.root, "zones.json")).also { store ->
        store.update { it.copy(zones = listOf(home, office), webhookEnabled = true) }
    }
    private fun transition(type: ZoneTransition.Type, time: String, id: String) =
        ZoneTransition("office", type, Instant.parse("2026-12-14T${time}Z"), id)
    @Test fun intermediateLateExitReplaysToTheSamePresenceAfterArrivalOrderDelivery() {
        val store = store()
        val events = listOf(transition(ZoneTransition.Type.ENTER, "08:00:00", "first"),
            transition(ZoneTransition.Type.ENTER, "08:20:00", "newer"),
            transition(ZoneTransition.Type.EXIT, "08:10:00", "late"))
        val received = mutableListOf<ZoneEventDto>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            received.add(Json.decodeFromString<ZoneEventDto>(exchange.requestBody.bufferedReader().use { it.readText() }))
            val bytes = "{\"ok\":true}".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            store.update { it.copy(serverUrl = "http://127.0.0.1:${server.address.port}", token = "test-token") }
            assertEquals(listOf(events[0]), store.record(listOf(events[0])))
            assertTrue(store.record(listOf(events[1])).isEmpty())
            assertTrue(store.record(listOf(events[2])).isEmpty())
            assertTrue(OutboxDrainer(store).drain())
            assertEquals(events.map { it.id }, received.map { it.id })
            val replayInside = received.sortedBy { it.occurredAt }.last().transition != "exit"
            assertEquals(store.read().snapshot.zones.getValue("office").inside, replayInside)
        } finally { server.stop(0) }
    }
    @Test fun onlyExplicitTrueAcknowledgesAndTheReplyIsAvailableToTheScreen() {
        val store = store()
        val attempt = AtomicInteger()
        val replies = listOf("{}", "{\"ok\":false}", "{\"ok\":true,\"state\":{\"office\":{\"inside\":true},\"phase\":\"work\"}}")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val bytes = replies[attempt.getAndIncrement()].toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            store.update { it.copy(serverUrl = "http://127.0.0.1:${server.address.port}", token = "test-token") }
            store.recordManual(transition(ZoneTransition.Type.ENTER, "08:00:00", "manual"))
            repeat(2) {
                assertFalse(OutboxDrainer(store).drain())
                assertEquals(listOf("manual"), store.read().outbox.map { event -> event.id })
                assertFalse("manual" in store.read().completedIds)
            }
            assertTrue(OutboxDrainer(store).drain())
            assertTrue(store.read().outbox.isEmpty())
            assertTrue(store.read().serverResponse!!.getValue("state").jsonObject.getValue("office").jsonObject.getValue("inside").jsonPrimitive.boolean)
        } finally { server.stop(0) }
    }
    @Test fun bootInvalidationSurvivesAnOfficeOnlyReplacement() = runBlocking {
        val store = store()
        store.update { it.copy(registeredConfiguration = it.registrationConfiguration()) }
        store.invalidateRegistration()
        store.update { it.copy(zones = listOf(home, office.copy(radiusMetres = 200f))) }
        val added = mutableListOf<Zone>()
        registerStored(store, true, { false }) { previous, desired, force ->
            applyRegistration(registrationPlan(previous, desired, force), desired, backend(added))
        }
        assertEquals(listOf(home, office.copy(radiusMetres = 200f)), added)
        assertFalse(store.read().needsRegistration())
    }
    @Test fun unregisterThenIdenticalEnableAddsBothZonesAgain() = runBlocking {
        val store = store()
        val added = mutableListOf<Zone>()
        suspend fun enable() = registerStored(store, true, { false }) { previous, desired, force ->
            applyRegistration(registrationPlan(previous, desired, force), desired, backend(added))
        }
        enable()
        store.update { it.copy(zones = emptyList()) }
        var removed = false
        unregisterStored(store) { removed = true }
        assertTrue(removed)
        store.update { it.copy(zones = listOf(home, office)) }
        enable()
        assertEquals(listOf(home, office, home, office), added)
    }
    @Test fun permissionLossAndStoppedRegistrationCannotPublishSuccess() = runBlocking {
        val store = store()
        store.update { it.copy(registeredConfiguration = it.registrationConfiguration()) }
        registerStored(store, false, { false }) { _, _, _ -> fail("No platform calls without permission") }
        assertTrue(store.read().registrationInvalidated)
        val status = store.read().registrationStatus
        var stopped = false
        registerStored(store, true, { stopped }) { _, _, _ -> stopped = true }
        assertTrue(store.read().registrationInvalidated)
        assertEquals(status, store.read().registrationStatus)
        val added = mutableListOf<Zone>()
        registerStored(store, true, { false }) { previous, desired, force ->
            applyRegistration(registrationPlan(previous, desired, force), desired, backend(added))
        }
        assertEquals(listOf(home, office), added)
        assertFalse(store.read().needsRegistration())
    }
    @Test fun recoveryRequestedDuringRegistrationCannotBeOverwrittenByTheOldWorker() = runBlocking {
        val store = store()
        registerStored(store, true, { false }) { _, _, _ -> store.invalidateRegistration() }
        assertNull(store.read().registeredConfiguration)
        val added = mutableListOf<Zone>()
        registerStored(store, true, { false }) { previous, desired, force ->
            applyRegistration(registrationPlan(previous, desired, force), desired, backend(added))
        }
        assertEquals(listOf(home, office), added)
    }
    private fun backend(added: MutableList<Zone>) = object : RegistrationBackend {
        override suspend fun add(zones: List<Zone>, configuration: RegistrationConfiguration) { added.addAll(zones) }
        override suspend fun remove(ids: List<String>) { }
    }
    private class Future : CompletableFuture<Unit>(), ListenableFuture<Unit> {
        override fun addListener(listener: Runnable, executor: Executor) { whenComplete { _, _ -> executor.execute(listener) } }
    }
    @Test fun cancelledSchedulingDoesNotStopTheNextBroadcast() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val calls = mutableListOf<String>()
            val queue = SerialReceiverQueue(scope) { calls.add("cancelled") }
            val future = Future()
            queue.submit({ awaitScheduled(future) }, { calls.add("first finished") })
            queue.submit({ calls.add("second ran") }, { calls.add("second finished") })
            future.cancel(false)
            assertEquals(listOf("cancelled", "first finished", "second ran", "second finished"), calls)
        } finally { scope.cancel() }
    }
    @Test fun parkingDepartureAfterAMissedDwellReachesTheHandler() {
        val store = store()
        store.update { it.copy(webhookEnabled = false, debounceDwell = false, debounceExit = false) }
        store.record(listOf(transition(ZoneTransition.Type.EXIT, "08:00:00", "first")))
        val departure = transition(ZoneTransition.Type.EXIT, "09:00:00", "departure")
        val handled = store.record(listOf(departure))
        assertEquals(listOf(departure), handled)
        assertTrue(store.read().outbox.isEmpty())
    }
    @Test fun unknownStoredFieldsDoNotPreventLoadingOrFutureUpdates() {
        val file = File(temporary.root, "unknown.json")
        file.writeText("{\"futureField\":{\"value\":1},\"deliveryStatus\":\"saved\"}")
        val store = ZoneFileStore(file)
        assertEquals("saved", store.read().deliveryStatus)
        store.update { it.copy(token = "test-token") }
        assertEquals("test-token", ZoneFileStore(file).read().token)
    }
    @Test fun retriesAlwaysChooseABoundedDelayAndNewEventsStartImmediately() {
        assertEquals(0L, outboxDelaySeconds(false))
        assertTrue(outboxDelaySeconds(true) in 1..60)
    }
    @Test fun structuredErrorIsARefusalRatherThanAParserCrash() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val bytes = "{\"ok\":false,\"error\":{\"detail\":\"bad event\"}}".toByteArray()
            exchange.sendResponseHeaders(400, bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            assertEquals(HttpResult.Rejected(400, "HTTP 400"), WebhookEmitter("http://127.0.0.1:${server.address.port}", "test-token").emit(ZoneEventDto("id", "home", "exit", 123)))
        } finally { server.stop(0) }
    }
}
