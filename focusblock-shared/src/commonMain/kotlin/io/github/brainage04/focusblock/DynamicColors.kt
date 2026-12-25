package io.github.brainage04.focusblock

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable

/** The colours made from the wallpaper, or null where the system has none. */
@Composable
internal expect fun dynamicColorScheme(darkTheme: Boolean): ColorScheme?
