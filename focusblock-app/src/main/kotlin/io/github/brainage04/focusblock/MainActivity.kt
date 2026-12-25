package io.github.brainage04.focusblock

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.gms.location.*
import com.google.android.gms.tasks.CancellationTokenSource
import io.github.brainage04.zonekit.*
import io.github.brainage04.zonekit.android.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

class MainActivity : ComponentActivity() {
    private var resumeRevision by mutableIntStateOf(0)
    override fun onResume() { super.onResume(); resumeRevision++ }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { FocusBlockTheme { Surface(Modifier.fillMaxSize()) { Screen(resumeRevision) } } }
    }

    @Composable
    private fun Screen(revision: Int) {
        val store = remember { ZoneStore.get(this) }
        val local by store.states.collectAsStateWithLifecycle()
        var url by remember { mutableStateOf(DEFAULT_SERVER_URL) }
        var token by remember { mutableStateOf("") }
        var settingsLoaded by remember { mutableStateOf(false) }
        val server = local.serverResponse
        var dateClock by remember { mutableStateOf(Instant.now()) }
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        var message by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        var lunchMinutes by rememberSaveable { mutableIntStateOf(LunchDuration.DEFAULT_MINUTES) }
        val scope = rememberCoroutineScope()
        val actions = remember { Mutex() }
        val registrar = remember { GeofenceRegistrar(this) }
        var hadPermissions by remember { mutableStateOf(registrar.hasAllPermissions()) }
        var permissionsRevision by remember { mutableIntStateOf(0) }
        val foreground = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissionsRevision++ }
        val background = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { permissionsRevision++ }
        suspend fun registerIfNeeded(force: Boolean = false) {
            withContext(Dispatchers.IO) {
                if (observeRegistrationPermissions(store, registrar.hasAllPermissions(), force)) {
                    RegistrationWorker.enqueue(this@MainActivity, force = force).result.get()
                }
            }
        }
        suspend fun refresh(forceRegistration: Boolean = false) {
            val settings = withContext(Dispatchers.IO) {
                store.update {
                    it.copy(
                        webhookEnabled = true,
                        transitionTypes = setOf(ZoneTransition.Type.ENTER, ZoneTransition.Type.EXIT),
                        initialTrigger = GeofencingRequest.INITIAL_TRIGGER_ENTER,
                    )
                }
            }
            val permissions = registrar.hasAllPermissions()
            val newlyGranted = permissions && !hadPermissions
            hadPermissions = permissions
            registerIfNeeded(newlyGranted || forceRegistration)
            if (settings.outbox.isNotEmpty()) withContext(Dispatchers.IO) { OutboxWorker.enqueue(this@MainActivity)?.result?.get() }
            if (settings.token.isBlank()) return
            when (val result = withContext(Dispatchers.IO) { executeCommand(store) { it.state() } }) {
                is FocusBlockResult.Success -> { registerIfNeeded(); message = "" }
                is FocusBlockResult.Refused -> message = result.error
                is FocusBlockResult.Retryable -> message = result.error
            }
        }
        fun perform(action: suspend () -> Unit) {
            if (busy) return
            scope.launch {
                actions.withLock {
                    busy = true
                    try { action() }
                    catch (e: Exception) {
                        if (e is CancellationException) throw e
                        message = e.message ?: e.javaClass.simpleName
                    } finally { busy = false }
                }
            }
        }
        fun command(action: (FocusBlockClient) -> FocusBlockResult) = perform {
            val result = withContext(Dispatchers.IO) { executeCommand(store, action) }
            when (result) {
                is FocusBlockResult.Success -> { registerIfNeeded(); message = "Updated" }
                is FocusBlockResult.Refused -> message = result.error
                is FocusBlockResult.Retryable -> message = result.error
            }
        }
        LaunchedEffect(revision, permissionsRevision) {
            actions.withLock {
                busy = true
                try {
                    withContext(Dispatchers.IO) { store.resetRetries() }
                    refresh(forceRegistration = true)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    message = e.message ?: e.javaClass.simpleName
                } finally { busy = false }
            }
        }
        LaunchedEffect(Unit) {
            try {
                val settings = withContext(Dispatchers.IO) { store.read() }
                if (settings.serverUrl.isNotBlank()) url = settings.serverUrl
                token = settings.token
                settingsLoaded = true
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                message = "Could not load settings: ${e.javaClass.simpleName}"
            }
        }
        val timeZone = remember(server) { serverTimeZone(server) }
        LaunchedEffect(lifecycle, timeZone, revision) {
            if (timeZone != null) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                officeDayClock(timeZone).collect { dateClock = it }
            }
        }
        val date = timeZone?.let { officeDayDate(dateClock, it).date }
        val currentServer = currentServerResponse(local, dateClock)
        val state = currentServer?.get("state")?.jsonObject
        val office = state?.get("office")?.jsonObject
        val summary = ServerStatus.from(currentServer)
        val provisionalOfficeDay = remember(server, local.outbox, date) {
            timeZone != null && possibleOfficeDay(server, local.outbox, dateClock, timeZone)
        }
        val currentZone = localZone(local)
        val gap = 12.dp
        Column(Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(gap)) {
            Text("FocusBlock", style = MaterialTheme.typography.headlineLarge)
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(gap)) {
                    Text("Status", style = MaterialTheme.typography.titleLarge)
                    Text("Local zone: $currentZone")
                    Text("Server office: ${summary.officePresence}")
                    Text("Office day: ${office?.get("day")?.jsonPrimitive?.booleanOrNull?.let { if (it) "yes" else "no" } ?: "unknown"}")
                    if (provisionalOfficeDay && office?.get("day")?.jsonPrimitive?.booleanOrNull != true) Text("Possible office day (awaiting server)")
                    Text("Phase: ${state?.get("phase")?.jsonPrimitive?.contentOrNull ?: "unknown"}")
                    Text("Reason: ${state?.get("reason")?.jsonPrimitive?.contentOrNull ?: "unknown"}")
                    Text("Ends: ${formatEnd(state?.get("phaseEnd")?.jsonPrimitive?.longOrNull)}")
                    Text("Lunch today: ${summary.lunchStatus}")
                    Text("Lunch ends: ${formatEnd(summary.lunchEnd)}")
                    Text("Delivery: ${local.deliveryStatus}")
                    Text("Pending events: ${local.outbox.size}")
                    Text(local.registrationStatus)
                    OutlinedButton(onClick = { perform { refresh() } }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Refresh") }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = { lunchMinutes = LunchDuration.stepped(lunchMinutes, -1) }, enabled = !busy && lunchMinutes > LunchDuration.MIN_MINUTES) { Text("-${LunchDuration.STEP_MINUTES}m") }
                Text(LunchDuration.label(lunchMinutes), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f), textAlign = TextAlign.Center)
                OutlinedButton(onClick = { lunchMinutes = LunchDuration.stepped(lunchMinutes, 1) }, enabled = !busy && lunchMinutes < LunchDuration.DEFAULT_MINUTES) { Text("+${LunchDuration.STEP_MINUTES}m") }
            }
            Button(onClick = { command { it.lunch(lunchMinutes) } }, enabled = !busy && local.token.isNotBlank(), modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp)) { Text("Start ${LunchDuration.label(lunchMinutes)} lunch break") }
            OutlinedButton(onClick = { command { it.resume() } }, enabled = !busy && local.token.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("End lunch / resume block") }
            for ((label, transition) in listOf("I'm at the office" to ZoneTransition.Type.ENTER, "I left the office" to ZoneTransition.Type.EXIT)) {
                OutlinedButton(onClick = { perform {
                    val event = ZoneTransition("office", transition, Instant.now(), UUID.randomUUID().toString())
                    withContext(Dispatchers.IO) {
                        store.recordManual(event)
                        OutboxWorker.enqueue(this@MainActivity)?.result?.get()
                    }
                    message = "Office event queued"
                } }, enabled = !busy && local.token.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text(label) }
            }
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(gap)) {
                    Text("Location permissions", style = MaterialTheme.typography.titleLarge)
                    if (!registrar.hasForegroundPermission()) {
                        Text("Allow precise location to set home and detect zone transitions.")
                        Button(onClick = { foreground.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)) }, modifier = Modifier.fillMaxWidth()) { Text("Allow precise location") }
                    } else if (!registrar.hasBackgroundPermission()) {
                        Text("Choose Allow all the time in Android location settings.")
                        Button(onClick = {
                            if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) background.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                            else startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                        }, modifier = Modifier.fillMaxWidth()) { Text("Allow background location") }
                    } else Text("Precise and background location allowed")
                    OutlinedButton(onClick = {
                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                    }, modifier = Modifier.fillMaxWidth()) { Text("Open Android settings") }
                    Text(if (local.zones.any { it.kind == "home" }) "Home is saved on this device" else "Home is not set")
                    Button(onClick = { perform {
                        val point = currentPoint()
                        withContext(Dispatchers.IO) {
                            store.update { state -> state.copy(zones = state.zones.filterNot { it.kind == "home" } + Zone("home", "Home", point, HOME_RADIUS_METRES, "home")) }
                        }
                        registerIfNeeded()
                        message = "Home saved"
                    } }, enabled = !busy && registrar.hasAllPermissions(), modifier = Modifier.fillMaxWidth()) { Text("Set home here") }
                }
            }
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(gap)) {
                    Text("Server", style = MaterialTheme.typography.titleLarge)
                    OutlinedTextField(url, { url = it }, label = { Text("Server base URL") }, enabled = settingsLoaded && !busy, singleLine = true, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                    OutlinedTextField(token, { token = it }, label = { Text("Bearer token") }, enabled = settingsLoaded && !busy, singleLine = true, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth())
                    Button(onClick = { perform {
                        when (val result = withContext(Dispatchers.IO) { connectFocusBlock(store, url.trim(), token.trim()) }) {
                            is FocusBlockResult.Success -> {
                                registerIfNeeded()
                                message = ""
                                withContext(Dispatchers.IO) { OutboxWorker.enqueue(this@MainActivity)?.result?.get() }
                            }
                            is FocusBlockResult.Refused -> message = result.error
                            is FocusBlockResult.Retryable -> message = result.error
                        }
                    } }, enabled = !busy && settingsLoaded, modifier = Modifier.fillMaxWidth()) { Text("Save and connect") }
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (message.isNotBlank()) Text(message)
        }
    }
    @SuppressLint("MissingPermission")
    private suspend fun currentPoint(): GeoPoint = suspendCancellableCoroutine { continuation ->
        check(GeofenceRegistrar(this).hasForegroundPermission()) { "Precise location permission required" }
        val cancellation = CancellationTokenSource()
        continuation.invokeOnCancellation { cancellation.cancel() }
        val request = CurrentLocationRequest.Builder().setPriority(Priority.PRIORITY_HIGH_ACCURACY).setDurationMillis(LOCATION_TIMEOUT_MS).build()
        LocationServices.getFusedLocationProviderClient(this).getCurrentLocation(request, cancellation.token).addOnCompleteListener { task ->
            if (continuation.isActive) {
                val location = if (task.isSuccessful) task.result else null
                if (location != null && (!location.hasAccuracy() || !acceptableHomeAccuracy(location.accuracy))) {
                    continuation.resumeWithException(IllegalStateException("Location accuracy must be within ${MAX_HOME_ACCURACY_METRES.toInt()} m. Try again outdoors."))
                } else if (location != null) continuation.resume(GeoPoint(location.latitude, location.longitude))
                else continuation.resumeWithException(task.exception ?: IllegalStateException("Current location unavailable. Check Android location settings and try again."))
            }
        }
    }
    private fun formatEnd(millis: Long?): String {
        if (millis == null) return "none"
        return DateTimeFormatter.ofPattern("EEE HH:mm z").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(millis))
    }
    companion object {
        const val HOME_RADIUS_METRES = 150f
        const val LOCATION_TIMEOUT_MS = 15_000L
        const val DEFAULT_SERVER_URL = ""
    }
}
