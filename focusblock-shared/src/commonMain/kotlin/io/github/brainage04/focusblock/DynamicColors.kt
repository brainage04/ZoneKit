package io.github.brainage04.focusblock

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable

@Composable
internal expect fun dynamicColorScheme(darkTheme: Boolean): ColorScheme?
