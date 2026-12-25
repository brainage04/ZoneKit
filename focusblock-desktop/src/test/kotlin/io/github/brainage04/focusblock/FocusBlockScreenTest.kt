package io.github.brainage04.focusblock

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.sun.net.httpserver.HttpServer
import io.github.brainage04.zonekit.GeoPoint
import io.github.brainage04.zonekit.android.ZoneFileStores
import io.github.brainage04.zonekit.android.ZoneStoreState
import io.github.brainage04.zonekit.android.registrationConfiguration
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private const val WAIT_MS = 10_000L
private val ANSWER = """{"ok":true,"config":{"office":{"name":"Office","latitude":0.5,"longitude":0.5,"radiusMetres":150},
    "departureWindow":{"timeZone":"UTC","start":"07:00","end":"09:00"}},
    "state":{"office":{"inside":true,"day":true},"phase":"work","reason":"office day"},"lunch":{"taken":false,"end":null}}"""

class FocusBlockScreenTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val temporary = TemporaryFolder()

    private val requests = CopyOnWriteArrayList<String>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val store by lazy { ZoneFileStores.get(temporary.root.resolve("focusblock.json")) }
    private val url get() = "http://127.0.0.1:${server.address.port}"
    private val owner = object : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
    }

    private class Phone(var foreground: Boolean, var background: Boolean) : PhoneLocation {
        val calls = CopyOnWriteArrayList<String>()
        override fun hasForegroundPermission() = foreground
        override fun hasBackgroundPermission() = background
        override fun hasAllPermissions() = foreground && background

        @Composable
        override fun rememberPermissionRequests(onAnswer: () -> Unit) = PermissionRequests({ foreground = true; onAnswer() }, { background = true; onAnswer() })
        override fun openSettings() { calls += "settings" }
        override fun configure(state: ZoneStoreState) = state.copy(webhookEnabled = true)
        override fun register(force: Boolean) { calls += if (force) "register again" else "register" }
        override fun deliver() { calls += "deliver" }
        override suspend fun currentPoint() = GeoPoint(0.25, 0.25)
    }

    @Before fun startServer() {
        server.createContext("/") { exchange ->
            requests += "${exchange.requestMethod} ${exchange.requestURI.path} ${exchange.requestBody.use { it.readBytes().decodeToString() }}".trim()
            val bytes = ANSWER.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @After fun stopServer() = server.stop(0)

    private fun show(phone: PhoneLocation?) = compose.setContent {
        CompositionLocalProvider(LocalLifecycleOwner provides owner) { FocusBlockTheme { FocusBlockScreen(store, phone) } }
    }

    private fun click(label: String) {
        compose.waitUntil(WAIT_MS) { runCatching { compose.onNodeWithText(label).assertIsEnabled() }.isSuccess }
        compose.onNodeWithText(label).performScrollTo().performClick()
    }

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(WAIT_MS, condition)
    private fun shows(text: String) = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

    @Test fun aComputerConnectsAndControlsLunchWithoutLocation() {
        show(phone = null)
        compose.waitUntil(WAIT_MS) { runCatching { compose.onNode(hasSetTextAction() and hasText("Server base URL")).assertIsEnabled() }.isSuccess }
        compose.onNode(hasSetTextAction() and hasText("Server base URL")).performTextReplacement(url)
        compose.onNode(hasSetTextAction() and hasText("Bearer token")).performTextReplacement("test-token")
        click("Save and connect")
        waitFor { shows("Phase: work") }
        click("-15m")
        click("Start 1h 15m lunch break")
        waitFor { "POST /v1/lunch {\"minutes\":75}" in requests }
        click("End lunch / resume block")
        waitFor { "POST /v1/resume {}" in requests }

        assertEquals("test-token", store.read().token)
        for (label in listOf("I'm at the office", "Location permissions", "Pending events: 0")) assertTrue(label, !shows(label))
    }

    @Test fun comingBackRefreshesAndRegistersOnTheSavedServer() {
        store.update { it.copy(serverUrl = url, token = "test-token") }
        val phone = Phone(foreground = true, background = true)
        show(phone)
        waitFor { shows("Phase: work") && "register again" in phone.calls }

        store.update { it.copy(registeredConfiguration = it.registrationConfiguration(), registrationInvalidated = false) }
        requests.clear(); phone.calls.clear()
        compose.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.STARTED }
        compose.waitForIdle()
        compose.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        waitFor { "GET /v1/state" in requests && "register again" in phone.calls }

        click("I'm at the office")
        waitFor { "deliver" in phone.calls && shows("Pending events: 1") }
        click("Set home here")
        waitFor { store.read().zones.any { it.kind == "home" } }
    }

    @Test fun registeringNeedsBothPermissions() {
        val phone = Phone(foreground = false, background = false)
        show(phone)
        waitFor { shows("Fine and background location permissions required") }
        // Every check without both permissions raises the revision.
        val checked = store.read().registrationRevision
        click("Allow precise location")
        waitFor { shows("Allow background location") && store.read().registrationRevision > checked }
        assertTrue(phone.calls.toString(), phone.calls.none { it.startsWith("register") })
        click("Allow background location")
        waitFor { "register again" in phone.calls && shows("Precise and background location allowed") }
    }
}
