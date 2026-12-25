package io.github.brainage04.zonekit.android

import com.sun.net.httpserver.HttpServer
import io.github.brainage04.zonekit.*
import java.io.File
import java.net.InetSocketAddress
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RoundFourStoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private val a = Zone("a", "A", GeoPoint(0.0, 0.0), 150f, "home")
    private val b = a.copy(id = "b", name = "B")

    @Test fun forcedRecoveryReaddsDesiredAAndRemovesObsoleteB() = runBlocking {
        val file = File(temporary.root, "registration.json")
        val store = ZoneFileStore(file)
        store.update { it.copy(zones = listOf(a, b), registeredConfiguration = it.copy(zones = listOf(a, b)).registrationConfiguration()) }
        store.update { it.copy(zones = listOf(a)) }
        store.invalidateRegistration()
        val reopened = ZoneFileStore(file)
        val active = mutableSetOf("a", "b")
        val added = mutableListOf<String>()
        val removed = mutableListOf<String>()
        val backend = object : RegistrationBackend {
            override suspend fun add(zones: List<Zone>, configuration: RegistrationConfiguration) {
                added.addAll(zones.map { it.id }); active.addAll(zones.map { it.id })
            }
            override suspend fun remove(ids: List<String>) { removed.addAll(ids); active.removeAll(ids.toSet()) }
        }
        registerStored(reopened, true, { false }) { previous, desired, force ->
            applyRegistration(registrationPlan(previous, desired, force), desired, backend)
        }
        assertEquals(listOf("a"), added)
        assertEquals(listOf("b"), removed)
        assertEquals(setOf("a"), active)
        assertFalse(ZoneFileStore(file).read().needsRegistration())
    }

    @Test fun canonicalFileConsumersKeepEachOthersPendingEvents() {
        val file = File(temporary.root, "shared.json")
        val first = ZoneStore.get(file)
        val second = ZoneStore.get(File(temporary.root, "./shared.json"))
        first.update { it.copy(zones = listOf(a), webhookEnabled = true) }
        second.read()
        first.recordManual(ZoneTransition("a", ZoneTransition.Type.EXIT, Instant.ofEpochMilli(123), "pending"))
        second.update { it.copy(zones = listOf(a, b)) }
        val persisted = ZoneFileStore(file).read()
        assertEquals(listOf("pending"), persisted.outbox.map { it.id })
        assertEquals(listOf(a, b), persisted.zones)
    }

    @Test fun deliveryFailuresBackOffToFiveMinutesAndResetOnNewEventResumeConnectionAndSuccess() {
        val status = AtomicInteger(503)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            val bytes = "{\"ok\":true}".toByteArray()
            exchange.sendResponseHeaders(status.get(), bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val store = ZoneFileStore(File(temporary.root, "retry.json"))
            store.update { it.copy(zones = listOf(a), webhookEnabled = true, serverUrl = "http://127.0.0.1:${server.address.port}", token = "test") }
            fun event(id: String) = store.recordManual(ZoneTransition("a", ZoneTransition.Type.EXIT, Instant.ofEpochMilli(123), id))
            fun failDelivery(): Long {
                assertFalse(OutboxDrainer(store).drain())
                return outboxDelaySeconds(true, store.read().deliveryRetryDelaySeconds)
            }
            event("first")
            assertEquals(listOf(30L, 60L, 120L, 240L, 300L, 300L), List(6) { failDelivery() })
            event("new")
            assertEquals(30L, failDelivery())
            assertEquals(60L, failDelivery())
            store.resetRetries()
            assertEquals(30L, failDelivery())
            store.update { it.copy(token = "new-connection") }
            assertEquals(30L, failDelivery())
            status.set(401)
            assertEquals(900L, failDelivery())
            store.resetRetries()
            assertEquals(900L, outboxDelaySeconds(false, store.read().deliveryRetryDelaySeconds))
            status.set(200)
            assertTrue(OutboxDrainer(store).drain())
            assertTrue(store.read().outbox.isEmpty())
            assertEquals(0, store.read().deliveryFailures)
            assertEquals(DELIVERY_RETRY_SECONDS, store.read().deliveryRetryDelaySeconds)
        } finally { server.stop(0) }
    }

    @Test fun registrationRecoveryDoublesToTheCapAndSuccessResetsIt() = runBlocking {
        val store = ZoneFileStore(File(temporary.root, "registration-retry.json"))
        store.update { it.copy(zones = listOf(a)) }
        val delays = mutableListOf<Long>()
        repeat(6) {
            try {
                registerStored(store, true, { false }) { _, _, _ -> throw IllegalStateException("Location disabled") }
                fail("Registration must fail")
            } catch (_: IllegalStateException) {
                store.registrationFailed("Location disabled")
                delays.add(registrationDelaySeconds(true, store.read().registrationFailures))
            }
        }
        assertEquals(listOf(30L, 60L, 120L, 240L, 300L, 300L), delays)
        registerStored(store, true, { false }) { _, _, _ -> }
        assertEquals(0, store.read().registrationFailures)
        assertFalse(store.read().needsRegistration())
    }
}
