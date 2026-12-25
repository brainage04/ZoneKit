package io.github.brainage04.zonekit.android

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.google.android.gms.location.*
import com.google.android.gms.tasks.Task
import io.github.brainage04.zonekit.Zone
import io.github.brainage04.zonekit.ZoneTransition
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val registrationMutex = Mutex()

class GeofenceRegistrar(private val context: Context) {
    private val client = LocationServices.getGeofencingClient(context)
    fun hasForegroundPermission() = granted(Manifest.permission.ACCESS_FINE_LOCATION)
    fun hasBackgroundPermission() = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
    fun hasAllPermissions() = hasForegroundPermission() && hasBackgroundPermission()
    @SuppressLint("MissingPermission")
    suspend fun register(
        zones: List<Zone>,
        transitions: Set<ZoneTransition.Type> = ZoneTransition.Type.entries.toSet(),
        loiteringDelayMs: Int = DEFAULT_LOITERING_DELAY_MS,
        initialTrigger: Int = 0,
        previous: RegistrationConfiguration? = null,
        force: Boolean = false,
    ) {
        registrationMutex.withLock {
            withContext(NonCancellable) {
                require(loiteringDelayMs >= 0 && transitions.isNotEmpty())
                val configuration = RegistrationConfiguration(zones, transitions, loiteringDelayMs, initialTrigger)
                val plan = registrationPlan(previous, configuration, force)
                if (plan.add.isNotEmpty()) require(hasAllPermissions()) { "Fine and background location permissions are required" }
                applyRegistration(plan, configuration, object : RegistrationBackend {
                    override suspend fun add(zones: List<Zone>, configuration: RegistrationConfiguration) {
                        val flags = transitions.fold(0) { value, type -> value or when (type) {
                            ZoneTransition.Type.ENTER -> Geofence.GEOFENCE_TRANSITION_ENTER
                            ZoneTransition.Type.EXIT -> Geofence.GEOFENCE_TRANSITION_EXIT
                            ZoneTransition.Type.DWELL -> Geofence.GEOFENCE_TRANSITION_DWELL
                        } }
                        val request = GeofencingRequest.Builder().setInitialTrigger(initialTrigger).addGeofences(zones.map { zone ->
                            Geofence.Builder().setRequestId(zone.id).setCircularRegion(zone.center.lat, zone.center.lon, zone.radiusMetres)
                                .setExpirationDuration(Geofence.NEVER_EXPIRE).setTransitionTypes(flags).setLoiteringDelay(loiteringDelayMs).build()
                        }).build()
                        client.addGeofences(request, pendingIntent()).awaitResult()
                    }
                    override suspend fun remove(ids: List<String>) { client.removeGeofences(ids).awaitResult() }
                })
            }
        }
    }
    suspend fun unregister() {
        registrationMutex.withLock { withContext(NonCancellable) {
            unregisterStored(ZoneStore.get(context)) { client.removeGeofences(pendingIntent()).awaitResult() }
        } }
    }
    private fun granted(permission: String) = ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    private fun pendingIntent() = PendingIntent.getBroadcast(context, 0, Intent(context, ZoneGeofenceReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
    companion object { const val DEFAULT_LOITERING_DELAY_MS = LOITERING_DELAY_MS }
}
private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { continuation ->
    addOnCompleteListener { task ->
        if (continuation.isActive) {
            if (task.isSuccessful) continuation.resume(task.result)
            else continuation.resumeWithException(task.exception ?: IllegalStateException("Play Services task cancelled"))
        }
    }
}
