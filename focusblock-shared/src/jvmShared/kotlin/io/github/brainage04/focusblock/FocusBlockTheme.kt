package io.github.brainage04.focusblock

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable

private val LightColors = lightColorScheme()
private val DarkColors = darkColorScheme()

@Composable
fun FocusBlockTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit,
) {
    val wallpaperColors = if (dynamicColor) dynamicColorScheme(darkTheme) else null
    MaterialTheme(colorScheme = wallpaperColors ?: if (darkTheme) DarkColors else LightColors, content = content)
}
