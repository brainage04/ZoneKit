package io.github.brainage04.zonekit.android

import io.github.brainage04.zonekit.*
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId

@Serializable
data class ZoneStoreState(
    val zones: List<Zone> = emptyList(),
    val snapshot: ZoneSnapshot = ZoneSnapshot(),
    val outbox: List<ZoneEventDto> = emptyList(),
    val completedIds: Set<String> = emptySet(),
    val serverUrl: String = "",
    val token: String = "",
    val deliveryStatus: String = "No events sent",
    val registrationStatus: String = "Zones not registered",
    val transitionTypes: Set<ZoneTransition.Type> = ZoneTransition.Type.entries.toSet(),
    val loiteringDelayMs: Int = LOITERING_DELAY_MS,
    val initialTrigger: Int = 0,
    val webhookEnabled: Boolean = false,
    val debounceDwell: Boolean = true,
    val debounceExit: Boolean = true,
    val serverResponse: kotlinx.serialization.json.JsonObject? = null,
    val serverRequestSequence: Long = 0,
    val serverResponseStarted: Long = 0,
    val serverResponseDate: String? = null,
    val deliveryRetryDelaySeconds: Long = DELIVERY_RETRY_SECONDS,
    val deliveryFailures: Int = 0,
    val registrationFailures: Int = 0,
    val registrationInvalidated: Boolean = false,
    val registeredConfiguration: RegistrationConfiguration? = null,
    val registrationRevision: Long = 0,
    val connectionRequestStarted: Long = 0,
)
data class DeliveryConnection(val serverUrl: String, val token: String)
fun ZoneStoreState.deliveryConnection() = DeliveryConnection(serverUrl, token)
fun ZoneStoreState.canDeliver() = webhookEnabled && outbox.isNotEmpty() && serverUrl.isNotBlank() && token.isNotBlank()
class ZoneFileStore internal constructor(private val file: File) {
    private val lock = Any()
    private var loaded = false
    private val mutableStates = MutableStateFlow(ZoneStoreState())
    val states: StateFlow<ZoneStoreState> = mutableStates.asStateFlow()
    fun read(): ZoneStoreState = synchronized(lock) {
        if (!loaded) {
            if (file.exists()) File(file.path + ".new").delete()
            mutableStates.value = if (file.exists()) Json { ignoreUnknownKeys = true }.decodeFromString<ZoneStoreState>(file.readText()) else ZoneStoreState()
            loaded = true
        }
        mutableStates.value
    }
    fun update(change: (ZoneStoreState) -> ZoneStoreState): ZoneStoreState = synchronized(lock) {
        val previous = read()
        val changed = change(previous)
        val connected = if (changed.serverUrl != previous.serverUrl || changed.token != previous.token)
            changed.copy(deliveryRetryDelaySeconds = DELIVERY_RETRY_SECONDS, deliveryFailures = 0, registrationFailures = 0) else changed
        val state = if (connected.completedIds.size > MAX_COMPLETED_IDS)
            connected.copy(completedIds = connected.completedIds.toList().takeLast(MAX_COMPLETED_IDS).toSet()) else connected
        if (state == previous) return@synchronized previous
        file.parentFile?.mkdirs()
        val pending = File(file.path + ".new")
        try {
            FileOutputStream(pending).use { output ->
                output.write(Json.encodeToString(state).toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            Files.move(pending.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { pending.delete() }
        mutableStates.value = state
        state
    }
    fun record(transitions: List<ZoneTransition>): List<ZoneTransition> {
        val accepted = mutableListOf<ZoneTransition>()
        update { state ->
            val machine = ZoneStateMachine(state.snapshot, state.debounceDwell, state.debounceExit)
            val pending = InMemoryZoneEventOutbox(state.outbox, state.completedIds)
            for (transition in transitions) {
                val zone = state.zones.find { it.id == transition.zoneId } ?: continue
                if (pending.contains(transition.id)) continue
                val advances = machine.accept(transition)
                if (advances) accepted.add(transition)
                if (state.webhookEnabled) pending.enqueue(transition.toDto(zone))
            }
            val queued = pending.pending()
            state.copy(snapshot = machine.snapshot(), outbox = queued,
                deliveryFailures = if (queued != state.outbox) 0 else state.deliveryFailures,
                deliveryRetryDelaySeconds = if (queued != state.outbox && state.deliveryRetryDelaySeconds != AUTHENTICATION_RETRY_SECONDS)
                    DELIVERY_RETRY_SECONDS else state.deliveryRetryDelaySeconds,
                registrationFailures = if (accepted.isNotEmpty()) 0 else state.registrationFailures)
        }
        return accepted
    }
    fun recordManual(transition: ZoneTransition) = update { state ->
        val zone = state.zones.firstOrNull { it.id == transition.zoneId }
            ?: throw IllegalArgumentException("Unknown zone: ${transition.zoneId}")
        val pending = InMemoryZoneEventOutbox(state.outbox, state.completedIds)
        if (pending.contains(transition.id)) return@update state
        val timestamp = maxOf(transition.occurredAt.toEpochMilli(), state.snapshot.zones[zone.id]?.occurredAt ?: Long.MIN_VALUE)
        val presence = ZonePresence(transition.type != ZoneTransition.Type.EXIT, timestamp, transition.type.name)
        if (state.webhookEnabled) pending.enqueue(transition.toDto(zone))
        state.copy(snapshot = ZoneSnapshot(state.snapshot.zones + (zone.id to presence)), outbox = pending.pending(),
            deliveryFailures = 0, registrationFailures = 0,
            deliveryRetryDelaySeconds = if (state.deliveryRetryDelaySeconds == AUTHENTICATION_RETRY_SECONDS) AUTHENTICATION_RETRY_SECONDS else DELIVERY_RETRY_SECONDS)
    }
    fun beginServerRequest(): Long = update { it.copy(serverRequestSequence = it.serverRequestSequence + 1) }.serverRequestSequence
    fun resetRetries() = update { it.copy(deliveryFailures = 0, registrationFailures = 0,
        deliveryRetryDelaySeconds = if (it.deliveryRetryDelaySeconds == AUTHENTICATION_RETRY_SECONDS) AUTHENTICATION_RETRY_SECONDS else DELIVERY_RETRY_SECONDS) }
    internal fun registrationFailed(status: String) = update {
        it.copy(registrationStatus = status, registrationFailures = it.registrationFailures + 1)
    }
    fun complete(id: String, connection: DeliveryConnection, status: String, response: JsonObject? = null,
        requestStarted: Long, observedAt: Instant = Instant.now()) = update { state ->
        if (state.deliveryConnection() != connection || !state.webhookEnabled || state.outbox.none { it.id == id }) return@update state
        val pending = InMemoryZoneEventOutbox(state.outbox, state.completedIds)
        pending.markDelivered(id)
        val acknowledged = state.copy(outbox = pending.pending(), completedIds = state.completedIds + id, deliveryStatus = status,
            deliveryRetryDelaySeconds = DELIVERY_RETRY_SECONDS, deliveryFailures = 0)
        // A valid acknowledgement is final even if the optional status cannot be dated.
        if (response == null || ("state" !in response && "lunch" !in response && "config" !in response)) {
            return@update acknowledged
        }
        try {
            acknowledged.withServerResponse(response, requestStarted, observedAt)
        } catch (_: DateTimeException) {
            acknowledged
        } catch (_: IllegalArgumentException) {
            acknowledged
        }
    }
    fun deliveryNeeded(): Boolean = read().canDeliver()
    fun invalidateRegistration(status: String? = null) = update { it.copy(
        registrationInvalidated = true, registrationRevision = it.registrationRevision + 1,
        registrationStatus = status ?: it.registrationStatus) }
    companion object { const val MAX_COMPLETED_IDS = 512 }
}

fun ZoneStoreState.withServerResponse(response: JsonObject, requestStarted: Long, observedAt: Instant = Instant.now()): ZoneStoreState {
    if (requestStarted < serverResponseStarted) return this
    val window = response["config"]?.jsonObject?.get("departureWindow")?.jsonObject
    val date = window?.get("timeZone")?.jsonPrimitive?.content?.let { observedAt.atZone(ZoneId.of(it)).toLocalDate().toString() }
    return copy(serverResponse = response, serverResponseStarted = requestStarted,
        serverRequestSequence = maxOf(serverRequestSequence, requestStarted), serverResponseDate = date)
}
