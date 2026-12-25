package io.github.brainage04.zonekit.android

import io.github.brainage04.zonekit.Zone
import io.github.brainage04.zonekit.ZoneTransition
import kotlinx.serialization.Serializable

@Serializable
data class RegistrationConfiguration(
    val zones: List<Zone>,
    val transitionTypes: Set<ZoneTransition.Type>,
    val loiteringDelayMs: Int,
    val initialTrigger: Int,
)
fun ZoneStoreState.registrationConfiguration() = RegistrationConfiguration(zones, transitionTypes, loiteringDelayMs, initialTrigger)
fun ZoneStoreState.needsRegistration() = registrationInvalidated || registeredConfiguration != registrationConfiguration()

internal data class RegistrationPlan(val add: List<Zone>, val removeIds: List<String>)
internal fun registrationPlan(previous: RegistrationConfiguration?, desired: RegistrationConfiguration, force: Boolean): RegistrationPlan {
    val previousById = previous?.zones.orEmpty().associateBy { it.id }
    val optionsChanged = previous == null || previous.transitionTypes != desired.transitionTypes ||
        previous.loiteringDelayMs != desired.loiteringDelayMs || previous.initialTrigger != desired.initialTrigger
    val desiredIds = desired.zones.mapTo(mutableSetOf()) { it.id }
    return RegistrationPlan(
        desired.zones.filter { force || optionsChanged || previousById[it.id] != it },
        previousById.keys.filter { it !in desiredIds },
    )
}
internal interface RegistrationBackend {
    suspend fun add(zones: List<Zone>, configuration: RegistrationConfiguration)
    suspend fun remove(ids: List<String>)
}
internal suspend fun applyRegistration(plan: RegistrationPlan, configuration: RegistrationConfiguration, backend: RegistrationBackend) {
    if (plan.add.isNotEmpty()) backend.add(plan.add, configuration)
    if (plan.removeIds.isNotEmpty()) backend.remove(plan.removeIds)
}

internal suspend fun registerStored(
    store: ZoneFileStore,
    hasPermissions: Boolean,
    shouldStop: () -> Boolean,
    register: suspend (RegistrationConfiguration?, RegistrationConfiguration, Boolean) -> Unit,
) {
    val state = store.read()
    val desired = state.registrationConfiguration()
    if (desired.zones.isNotEmpty() && !hasPermissions) {
        store.invalidateRegistration("Fine and background location permissions required")
        return
    }
    if (!state.needsRegistration()) return
    register(state.registeredConfiguration, desired, state.registrationInvalidated)
    if (shouldStop()) return
    store.update {
        if (it.registrationRevision != state.registrationRevision || it.registrationConfiguration() != desired) it
        else it.copy(registeredConfiguration = desired, registrationInvalidated = false, registrationFailures = 0,
            registrationStatus = if (desired.zones.isEmpty()) "No zones configured" else "Zones registered")
    }
}

internal suspend fun unregisterStored(store: ZoneFileStore, remove: suspend () -> Unit) {
    store.invalidateRegistration()
    remove()
}
