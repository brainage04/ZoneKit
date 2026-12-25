package io.github.brainage04.focusblock

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val DARK_LUMINANCE = 0.2f
private const val LIGHT_LUMINANCE = 0.8f

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FocusBlockThemeTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private fun background(): Float {
        var luminance = Float.NaN
        compose.setContent { FocusBlockTheme(dynamicColor = false) { luminance = MaterialTheme.colorScheme.background.luminance() } }
        compose.waitForIdle()
        return luminance
    }

    @Test
    @Config(qualifiers = "night")
    fun nightDeviceGetsDarkScheme() {
        assertTrue(background() < DARK_LUMINANCE)
    }

    @Test
    @Config(qualifiers = "notnight")
    fun dayDeviceGetsLightScheme() {
        assertTrue(background() > LIGHT_LUMINANCE)
    }
}
