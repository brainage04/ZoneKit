package io.github.brainage04.focusblock

import android.Manifest
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Only Android 10 still has a dialog for background location, later versions need the settings page. */
@RunWith(RobolectricTestRunner::class)
class BackgroundPermissionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun askForBackground() {
        lateinit var requests: PermissionRequests
        compose.setContent { requests = AndroidPhoneLocation(compose.activity).rememberPermissionRequests {} }
        compose.runOnIdle { requests.background() }
    }

    @Test
    @Config(sdk = [29])
    fun android10Asks() {
        askForBackground()
        assertArrayEquals(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), shadowOf(compose.activity).lastRequestedPermission.requestedPermissions)
    }

    @Test
    @Config(sdk = [35])
    fun laterVersionsOpenTheSettings() {
        askForBackground()
        assertNull(shadowOf(compose.activity).lastRequestedPermission)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, shadowOf(compose.activity).nextStartedActivity.action)
    }
}
