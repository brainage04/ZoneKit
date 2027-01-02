package io.github.brainage04.zonekit.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.google.common.util.concurrent.ListenableFuture
import android.util.Log
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent
import io.github.brainage04.zonekit.ZoneTransition
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.*

interface ZoneTransitionHandler {
    suspend fun onZoneTransitions(transitions: List<ZoneTransition>)
}

private object ReceiverProcessing {
    val queue = SerialReceiverQueue(CoroutineScope(SupervisorJob() + Dispatchers.IO)) {
        Log.e("ZoneKit", "Receiver processing failed: ${it.javaClass.simpleName}")
    }
}

class ZoneGeofenceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val event = GeofencingEvent.fromIntent(intent) ?: return
        if (event.hasError()) {
            val pending = goAsync()
            ReceiverProcessing.queue.submit({
                ZoneStore.get(context).invalidateRegistration("Geofencing unavailable: ${event.errorCode}")
                awaitScheduled(RegistrationWorker.enqueue(context, force = true, recovery = true).result)
            }, pending::finish)
            return
        }
        val type = when (event.geofenceTransition) {
            Geofence.GEOFENCE_TRANSITION_ENTER -> ZoneTransition.Type.ENTER
            Geofence.GEOFENCE_TRANSITION_EXIT -> ZoneTransition.Type.EXIT
            Geofence.GEOFENCE_TRANSITION_DWELL -> ZoneTransition.Type.DWELL
            else -> return
        }
        val location = event.triggeringLocation ?: return
        val occurredAt = Instant.ofEpochMilli(location.time)
        val transitions = event.triggeringGeofences.orEmpty().map { ZoneTransition(it.requestId, type, occurredAt, UUID.randomUUID().toString()) }
        val pending = goAsync()
        ReceiverProcessing.queue.submit({
            geofenceAction(
                { ZoneStore.get(context).record(transitions) },
                { accepted -> (context.applicationContext as? ZoneTransitionHandler)?.onZoneTransitions(accepted) },
                { OutboxWorker.enqueue(context)?.result },
            )
        }, pending::finish)
    }
}
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIMEZONE_CHANGED)) {
            val pending = goAsync()
            ReceiverProcessing.queue.submit({
                val store = ZoneStore.get(context)
                store.resetRetries()
                bootAction(
                    { RegistrationWorker.enqueue(context, force = true).result },
                    { OutboxWorker.enqueue(context)?.result },
                )
            }, pending::finish)
        }
    }
}

internal suspend fun bootAction(
    registration: () -> ListenableFuture<*>,
    delivery: () -> ListenableFuture<*>?,
) {
    // Re-registering geofences and flushing the durable outbox are independent recovery jobs.
    try {
        awaitScheduled(registration())
    } finally {
        delivery()?.let { awaitScheduled(it) }
    }
}

internal suspend fun geofenceAction(
    record: () -> List<ZoneTransition>,
    handle: suspend (List<ZoneTransition>) -> Unit,
    delivery: () -> ListenableFuture<*>?,
) {
    val accepted = record()
    try {
        if (accepted.isNotEmpty()) handle(accepted)
    } finally {
        delivery()?.let { awaitScheduled(it) }
    }
}
