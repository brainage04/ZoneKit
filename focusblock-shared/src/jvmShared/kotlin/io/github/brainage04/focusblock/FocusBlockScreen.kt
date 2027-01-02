package io.github.brainage04.focusblock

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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.brainage04.zonekit.*
import io.github.brainage04.zonekit.android.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

private const val HOME_RADIUS_METRES = 150f
private const val DEFAULT_SERVER_URL = ""

class PermissionRequests(val foreground: () -> Unit, val background: () -> Unit)

interface PhoneLocation {
    fun hasForegroundPermission(): Boolean
    fun hasBackgroundPermission(): Boolean
    fun hasAllPermissions(): Boolean

    @Composable
    fun rememberPermissionRequests(onAnswer: () -> Unit): PermissionRequests
    fun openSettings()
    fun configure(state: ZoneStoreState): ZoneStoreState

    /** Blocks until the registration is scheduled, as [deliver] does for the pending events. */
    fun register(force: Boolean)
    fun deliver()
    suspend fun currentPoint(): GeoPoint
}

@Composable
fun FocusBlockScreen(store: ZoneFileStore, phone: PhoneLocation?) {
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
    var hadPermissions by remember { mutableStateOf(phone?.hasAllPermissions() == true) }
    var permissionsRevision by remember { mutableIntStateOf(0) }
    var revision by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        revision++
        onPauseOrDispose {}
    }
    suspend fun registerIfNeeded(force: Boolean = false) {
        if (phone != null) withContext(Dispatchers.IO) {
            if (observeRegistrationPermissions(store, phone.hasAllPermissions(), force)) phone.register(force)
        }
    }
    suspend fun refresh(forceRegistration: Boolean = false) {
        val settings = withContext(Dispatchers.IO) { if (phone == null) store.read() else store.update(phone::configure) }
        val permissions = phone?.hasAllPermissions() == true
        val newlyGranted = permissions && !hadPermissions
        hadPermissions = permissions
        registerIfNeeded(newlyGranted || forceRegistration)
        if (settings.outbox.isNotEmpty()) withContext(Dispatchers.IO) { phone?.deliver() }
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
        if (revision == 0) return@LaunchedEffect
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
    val state = currentServer?.get("state") as? JsonObject
    val office = state?.get("office") as? JsonObject
    val officeDay = (office?.get("day") as? JsonPrimitive)?.booleanOrNull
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
                if (phone != null) Text("Local zone: $currentZone")
                Text("Server office: ${summary.officePresence}")
                Text("Office day: ${officeDay?.let { if (it) "yes" else "no" } ?: "unknown"}")
                if (provisionalOfficeDay && officeDay != true) Text("Possible office day (awaiting server)")
                Text("Phase: ${(state?.get("phase") as? JsonPrimitive)?.contentOrNull ?: "unknown"}")
                Text("Reason: ${(state?.get("reason") as? JsonPrimitive)?.contentOrNull ?: "unknown"}")
                Text("Ends: ${formatEnd((state?.get("phaseEnd") as? JsonPrimitive)?.longOrNull)}")
                Text("Lunch today: ${summary.lunchStatus}")
                Text("Lunch ends: ${formatEnd(summary.lunchEnd)}")
                if (phone != null) {
                    Text("Delivery: ${local.deliveryStatus}")
                    Text("Pending events: ${local.outbox.size}")
                    Text(local.registrationStatus)
                }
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
        if (phone != null) {
            val requests = phone.rememberPermissionRequests { permissionsRevision++ }
            for ((label, transition) in listOf("I'm at the office" to ZoneTransition.Type.ENTER, "I left the office" to ZoneTransition.Type.EXIT)) {
                OutlinedButton(onClick = { perform {
                    val event = ZoneTransition("office", transition, Instant.now(), UUID.randomUUID().toString())
                    withContext(Dispatchers.IO) {
                        store.recordManual(event)
                        phone.deliver()
                    }
                    message = "Office event queued"
                } }, enabled = !busy && local.token.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text(label) }
            }
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(gap)) {
                    Text("Location permissions", style = MaterialTheme.typography.titleLarge)
                    if (!phone.hasForegroundPermission()) {
                        Text("Allow precise location to set home and detect zone transitions.")
                        Button(onClick = requests.foreground, modifier = Modifier.fillMaxWidth()) { Text("Allow precise location") }
                    } else if (!phone.hasBackgroundPermission()) {
                        Text("Choose Allow all the time in Android location settings.")
                        Button(onClick = requests.background, modifier = Modifier.fillMaxWidth()) { Text("Allow background location") }
                    } else Text("Precise and background location allowed")
                    OutlinedButton(onClick = phone::openSettings, modifier = Modifier.fillMaxWidth()) { Text("Open Android settings") }
                    Text(if (local.zones.any { it.kind == "home" }) "Home is saved on this device" else "Home is not set")
                    Button(onClick = { perform {
                        val point = phone.currentPoint()
                        withContext(Dispatchers.IO) {
                            store.update { state -> state.copy(zones = state.zones.filterNot { it.kind == "home" } + Zone("home", "Home", point, HOME_RADIUS_METRES, "home")) }
                        }
                        registerIfNeeded()
                        message = "Home saved"
                    } }, enabled = !busy && phone.hasAllPermissions(), modifier = Modifier.fillMaxWidth()) { Text("Set home here") }
                }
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
                            withContext(Dispatchers.IO) { phone?.deliver() }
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

private fun formatEnd(millis: Long?): String {
    if (millis == null) return "none"
    return DateTimeFormatter.ofPattern("EEE HH:mm z").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(millis))
}
