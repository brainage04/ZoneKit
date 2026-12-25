package io.github.brainage04.zonekit.android

import io.github.brainage04.zonekit.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RegistrationConfigurationTest {
    private val home = Zone("home", "Home", GeoPoint(0.0, 0.0), 150f, "home")
    private val office = home.copy(id = "office", name = "Office", kind = "office")
    private fun configuration(zones: List<Zone> = listOf(home, office)) =
        RegistrationConfiguration(zones, setOf(ZoneTransition.Type.ENTER, ZoneTransition.Type.EXIT), GeofenceRegistrar.DEFAULT_LOITERING_DELAY_MS, 0)
    @Test fun unchangedRefreshDoesNoPlatformWorkButRecoveryReinstallsZones() = runBlocking {
        val current = configuration()
        val calls = mutableListOf<String>()
        val backend = object : RegistrationBackend {
            override suspend fun add(zones: List<Zone>, configuration: RegistrationConfiguration) { calls.add("add") }
            override suspend fun remove(ids: List<String>) { calls.add("remove") }
        }
        applyRegistration(registrationPlan(current, current, false), current, backend)
        assertTrue(calls.isEmpty())
        assertFalse(ZoneStoreState(zones = current.zones, transitionTypes = current.transitionTypes,
            loiteringDelayMs = current.loiteringDelayMs, initialTrigger = current.initialTrigger,
            registeredConfiguration = current).needsRegistration())
        assertEquals(current.zones, registrationPlan(current, current, true).add)
        assertEquals(current.zones, registrationPlan(null, current, false).add)
    }
    @Test fun failedReplacementDoesNotRemoveAnUnaffectedZoneOrTheOldDefinition() = runBlocking {
        val current = configuration()
        val changed = current.copy(zones = listOf(home.copy(radiusMetres = 200f)))
        val active = current.zones.associateByTo(linkedMapOf()) { it.id }
        val calls = mutableListOf<String>()
        var available = false
        val backend = object : RegistrationBackend {
            override suspend fun add(zones: List<Zone>, configuration: RegistrationConfiguration) {
                calls.add("add ${zones.map { it.id }}")
                if (!available) throw IllegalStateException("Play Services unavailable")
                zones.forEach { active[it.id] = it }
            }
            override suspend fun remove(ids: List<String>) { calls.add("remove"); ids.forEach(active::remove) }
        }
        try { applyRegistration(registrationPlan(current, changed, false), changed, backend); fail("Replacement must fail") }
        catch (_: IllegalStateException) { }
        assertEquals(current.zones.associateBy { it.id }, active)
        assertEquals(listOf("add [home]"), calls)
        available = true
        applyRegistration(registrationPlan(current, changed, false), changed, backend)
        assertEquals(changed.zones.associateBy { it.id }, active)
        assertEquals(listOf("add [home]", "add [home]", "remove"), calls)
    }
    @Test fun changedIdsAreReplacedBeforeRemovedIdsAndEmptyConfigurationAddsNothing() = runBlocking {
        val current = configuration()
        val changed = current.copy(zones = listOf(home.copy(radiusMetres = 200f)))
        val calls = mutableListOf<String>()
        val backend = object : RegistrationBackend {
            override suspend fun add(zones: List<Zone>, configuration: RegistrationConfiguration) { calls.add("add ${zones.map { it.id }}") }
            override suspend fun remove(ids: List<String>) { calls.add("remove $ids") }
        }
        applyRegistration(registrationPlan(current, changed, false), changed, backend)
        assertEquals(listOf("add [home]", "remove [office]"), calls)
        calls.clear()
        val empty = configuration(emptyList())
        applyRegistration(registrationPlan(null, empty, false), empty, backend)
        assertTrue(calls.isEmpty())
    }
}
