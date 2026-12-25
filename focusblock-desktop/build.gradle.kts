import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.jar.Attributes
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":focusblock-shared"))
    implementation(compose.desktop.currentOs)
    implementation(libs.compose.material3)
    implementation(libs.kotlinx.coroutines.swing)
    testImplementation(libs.junit)
    testImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.kotlinx.serialization.json)
    testImplementation(libs.lifecycle.runtime.compose)
}

val installerIcons by tasks.registering {
    description = "Wraps the window icon in the formats Windows and macOS installers take."
    val png = layout.projectDirectory.file("src/main/resources/icon.png").asFile
    val folder = layout.buildDirectory.dir("icons")
    inputs.file(png)
    outputs.dir(folder)
    doLast {
        val picture = png.readBytes()
        val dimensions = ByteBuffer.wrap(picture.copyOfRange(16, 24))
        check(picture.decodeToString(1, 4) == "PNG" && dimensions.getInt() == 256 && dimensions.getInt() == 256) { "$png is not a PNG of 256 x 256 pixels" }
        // One 32-bit picture. A width and height of 0 stand for 256: https://learn.microsoft.com/en-us/previous-versions/ms997538(v=msdn.10)
        val ico = ByteBuffer.allocate(22 + picture.size).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(0).putShort(1).putShort(1)
            .put(0).put(0).put(0).put(0).putShort(1).putShort(32).putInt(picture.size).putInt(22)
            .put(picture)
        val icns = ByteBuffer.allocate(16 + picture.size)
            .put("icns".toByteArray()).putInt(16 + picture.size)
            .put("ic08".toByteArray()).putInt(8 + picture.size)
            .put(picture)
        folder.get().file("icon.ico").asFile.writeBytes(ico.array())
        folder.get().file("icon.icns").asFile.writeBytes(icns.array())
    }
}

compose.desktop {
    application {
        mainClass = "io.github.brainage04.focusblock.MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.AppImage, TargetFormat.Dmg, TargetFormat.Msi)
            packageName = "FocusBlock"
            packageVersion = "1.0.0"
            linux { iconFile = layout.projectDirectory.file("src/main/resources/icon.png") }
            macOS { iconFile = layout.file(installerIcons.map { it.outputs.files.singleFile.resolve("icon.icns") }) }
            windows { iconFile = layout.file(installerIcons.map { it.outputs.files.singleFile.resolve("icon.ico") }) }
        }
    }
}

// Java's Linux launcher often crashes at the start when its list of jars is long, so one jar names them all.
// Fixed after Java 25: https://bugs.openjdk.org/browse/JDK-8380085
if (System.getProperty("os.name") == "Linux") {
    tasks.withType<AbstractJPackageTask>().matching { it.targetFormat == TargetFormat.AppImage && it.name.endsWith("DistributableImpl") }.configureEach {
        val launcherConfig = destinationDir.file(packageName.map { "$it/lib/app/$it.cfg" })
        doLast {
            val config = launcherConfig.get().asFile
            val prefix = "app.classpath=\$APPDIR/"
            val (jars, settings) = config.readLines().partition { it.startsWith(prefix) }
            check(jars.isNotEmpty()) { "$config lists no jars" }
            val manifest = Manifest()
            manifest.mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            manifest.mainAttributes[Attributes.Name.CLASS_PATH] =
                jars.joinToString(" ") { URI(null, null, it.removePrefix(prefix), null).rawPath }
            JarOutputStream(config.resolveSibling("classpath.jar").outputStream(), manifest).close()
            val section = settings.indexOf("[Application]") + 1
            check(section > 0) { "$config has no [Application] section" }
            config.writeText((settings.take(section) + "${prefix}classpath.jar" + settings.drop(section)).joinToString("\n", postfix = "\n"))
        }
    }
}
