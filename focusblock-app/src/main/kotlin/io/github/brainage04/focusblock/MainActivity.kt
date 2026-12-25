package io.github.brainage04.focusblock

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import io.github.brainage04.zonekit.android.ZoneStore

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val store = ZoneStore.get(this)
        val phone = AndroidPhoneLocation(this)
        setContent { FocusBlockTheme { Surface(Modifier.fillMaxSize()) { FocusBlockScreen(store, phone) } } }
    }
}
