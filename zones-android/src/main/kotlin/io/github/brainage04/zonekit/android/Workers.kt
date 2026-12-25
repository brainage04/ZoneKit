package io.github.brainage04.zonekit.android

import android.content.Context
import androidx.work.*
import java.util.concurrent.TimeUnit

const val DELIVERY_RETRY_SECONDS = 30L
const val AUTHENTICATION_RETRY_SECONDS = 15 * 60L
const val MAX_RETRY_SECONDS = 5 * 60L

class OutboxWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val delivered = OutboxDrainer(ZoneStore.get(applicationContext)).drain { isStopped }
        if (!delivered && !isStopped) enqueue(applicationContext, retry = true)?.result?.get()
        Result.success()
    }
    companion object {
        fun enqueue(context: Context, retry: Boolean = false): Operation? {
            val state = ZoneStore.get(context).read()
            if (!state.canDeliver()) return null
            val request = OneTimeWorkRequestBuilder<OutboxWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInitialDelay(outboxDelaySeconds(retry, state.deliveryRetryDelaySeconds), TimeUnit.SECONDS).build()
            val policy = if (retry) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE
            return WorkManager.getInstance(context).enqueueUniqueWork("zonekit-delivery", policy, request)
        }
    }
}
class RegistrationWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val store = ZoneStore.get(applicationContext)
        val registrar = GeofenceRegistrar(applicationContext)
        try {
            registerStored(store, registrar.hasAllPermissions(), { isStopped }) { previous, desired, force ->
                registrar.register(desired.zones, desired.transitionTypes, desired.loiteringDelayMs, desired.initialTrigger, previous, force)
            }
            Result.success()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            store.registrationFailed("Registration failed: ${e.javaClass.simpleName}")
            if (!isStopped) enqueue(applicationContext, recovery = true)?.result?.get()
            Result.success()
        }
    }
    companion object {
        fun enqueue(context: Context, force: Boolean = false, recovery: Boolean = false): Operation {
            val store = ZoneStore.get(context)
            if (force) store.invalidateRegistration()
            val state = store.read()
            val request = OneTimeWorkRequestBuilder<RegistrationWorker>()
                .setInitialDelay(registrationDelaySeconds(recovery, state.registrationFailures), TimeUnit.SECONDS).build()
            val policy = if (recovery) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE
            return WorkManager.getInstance(context).enqueueUniqueWork("zonekit-registration", policy, request)
        }
    }
}

internal fun outboxDelaySeconds(retry: Boolean, retryDelaySeconds: Long = DELIVERY_RETRY_SECONDS): Long =
    if (retry || retryDelaySeconds == AUTHENTICATION_RETRY_SECONDS) retryDelaySeconds else 0L
internal fun retryDelaySeconds(failures: Int): Long =
    (DELIVERY_RETRY_SECONDS * (1L shl (failures - 1).coerceIn(0, 4))).coerceAtMost(MAX_RETRY_SECONDS)
internal fun registrationDelaySeconds(recovery: Boolean, failures: Int = 1): Long =
    if (recovery) retryDelaySeconds(failures) else 0L
internal fun deliveryFailureDelaySeconds(authenticationRejected: Boolean, failures: Int = 1): Long =
    if (authenticationRejected) AUTHENTICATION_RETRY_SECONDS else retryDelaySeconds(failures)
