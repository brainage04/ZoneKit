package io.github.brainage04.focusblock

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import io.github.brainage04.zonekit.android.ZoneFileStores
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import org.jetbrains.skia.Image

private val WINDOW_SIZE = DpSize(440.dp, 900.dp)

fun main() {
    val folder = dataFolder(System.getProperty("os.name"), System.getenv(), Path.of(System.getProperty("user.home")))
    val store = ZoneFileStores.get(privateFolder(folder).resolve("focusblock.json").toFile())
    application {
        val icon = remember { icon() }
        Window(onCloseRequest = ::exitApplication, title = "FocusBlock", icon = icon, state = rememberWindowState(size = WINDOW_SIZE)) {
            FocusBlockTheme { Surface(Modifier.fillMaxSize()) { FocusBlockScreen(store, phone = null) } }
        }
    }
}

private fun dataFolder(system: String, environment: Map<String, String>, home: Path): Path = when {
    system.startsWith("Windows") -> Path.of(checkNotNull(environment["APPDATA"]) { "APPDATA is not set" }).resolve("FocusBlock")
    system.startsWith("Mac") -> home.resolve("Library/Application Support/FocusBlock")
    else -> (environment["XDG_DATA_HOME"]?.takeIf { it.isNotEmpty() }?.let(Path::of) ?: home.resolve(".local/share")).resolve("focusblock")
}

/** The file inside holds the server's token. */
private fun privateFolder(folder: Path): Path {
    Files.createDirectories(folder)
    if ("posix" in folder.fileSystem.supportedFileAttributeViews()) Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"))
    return folder
}

private fun icon(): Painter = checkNotNull(object {}.javaClass.getResourceAsStream("/icon.png")) { "icon.png is missing from the app" }
    .use { BitmapPainter(Image.makeFromEncoded(it.readAllBytes()).toComposeImageBitmap()) }
