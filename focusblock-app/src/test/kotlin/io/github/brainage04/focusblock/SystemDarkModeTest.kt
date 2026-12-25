package io.github.brainage04.focusblock

import android.graphics.Color
import android.util.TypedValue
import android.view.ContextThemeWrapper
import androidx.activity.ComponentActivity
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val DARK_LUMINANCE = 0.2f
private const val LIGHT_LUMINANCE = 0.8f

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SystemDarkModeTest {
    private fun windowLuminance(): Float {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val themed = ContextThemeWrapper(activity, activity.applicationInfo.theme)
        val value = TypedValue()
        assertTrue(themed.theme.resolveAttribute(android.R.attr.windowBackground, value, true))
        return Color.luminance(value.data)
    }

    @Test
    @Config(qualifiers = "night")
    fun nightDeviceOpensOnDarkWindow() {
        assertTrue(windowLuminance() < DARK_LUMINANCE)
    }

    @Test
    @Config(qualifiers = "notnight")
    fun dayDeviceOpensOnLightWindow() {
        assertTrue(windowLuminance() > LIGHT_LUMINANCE)
    }
}
