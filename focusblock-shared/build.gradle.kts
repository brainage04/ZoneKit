plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    androidLibrary {
        namespace = "io.github.brainage04.focusblock.shared"
        compileSdk { version = release(37) { minorApiLevel = 1 } }
        minSdk = 26
    }
    jvm("desktop")
    jvmToolchain(17)

    sourceSets {
        commonMain.dependencies {
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material3)
            implementation(libs.compose.ui)
            implementation(libs.lifecycle.runtime.compose)
        }
        // The client, the status rules and the screen use java.net and java.time, so they are compiled into both JVM targets.
        androidMain {
            kotlin.srcDir("src/jvmShared/kotlin")
            dependencies { api(project(":zones-android")) }
        }
        getByName("desktopMain") {
            kotlin.srcDir("src/jvmShared/kotlin")
            kotlin.srcDir(rootProject.file("zones-android/src/jvm/kotlin"))
            dependencies { api(project(":zones-core")) }
        }
    }
}
