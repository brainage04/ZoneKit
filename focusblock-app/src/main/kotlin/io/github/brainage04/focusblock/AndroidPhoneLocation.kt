package io.github.brainage04.focusblock

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import com.google.android.gms.location.*
import com.google.android.gms.tasks.CancellationTokenSource
import io.github.brainage04.zonekit.*
import io.github.brainage04.zonekit.android.*
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

private const val LOCATION_TIMEOUT_MS = 15_000L

class AndroidPhoneLocation(private val activity: Activity) : PhoneLocation {
    private val registrar = GeofenceRegistrar(activity)

    override fun hasForegroundPermission() = registrar.hasForegroundPermission()
    override fun hasBackgroundPermission() = registrar.hasBackgroundPermission()
    override fun hasAllPermissions() = registrar.hasAllPermissions()

    @Composable
    override fun rememberPermissionRequests(onAnswer: () -> Unit): PermissionRequests {
        val foreground = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { onAnswer() }
        val background = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { onAnswer() }
        return PermissionRequests(
            foreground = { foreground.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)) },
            background = {
                if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) background.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                else openSettings()
            },
        )
    }

    override fun openSettings() =
        activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}")))

    override fun configure(state: ZoneStoreState) = state.copy(
        webhookEnabled = true,
        transitionTypes = setOf(ZoneTransition.Type.ENTER, ZoneTransition.Type.EXIT),
        initialTrigger = GeofencingRequest.INITIAL_TRIGGER_ENTER,
    )

    override fun register(force: Boolean) {
        RegistrationWorker.enqueue(activity, force = force).result.get()
    }

    override fun deliver() {
        OutboxWorker.enqueue(activity)?.result?.get()
    }

    @SuppressLint("MissingPermission") // lint does not follow hasForegroundPermission()
    override suspend fun currentPoint(): GeoPoint = suspendCancellableCoroutine { continuation ->
        check(hasForegroundPermission()) { "Precise location permission required" }
        val cancellation = CancellationTokenSource()
        continuation.invokeOnCancellation { cancellation.cancel() }
        val request = CurrentLocationRequest.Builder().setPriority(Priority.PRIORITY_HIGH_ACCURACY).setDurationMillis(LOCATION_TIMEOUT_MS).build()
        LocationServices.getFusedLocationProviderClient(activity).getCurrentLocation(request, cancellation.token).addOnCompleteListener { task ->
            if (continuation.isActive) {
                val location = if (task.isSuccessful) task.result else null
                if (location != null && (!location.hasAccuracy() || !acceptableHomeAccuracy(location.accuracy))) {
                    continuation.resumeWithException(IllegalStateException("Location accuracy must be within ${MAX_HOME_ACCURACY_METRES.toInt()} m. Try again outdoors."))
                } else if (location != null) continuation.resume(GeoPoint(location.latitude, location.longitude))
                else continuation.resumeWithException(task.exception ?: IllegalStateException("Current location unavailable. Check Android location settings and try again."))
            }
        }
    }
}
