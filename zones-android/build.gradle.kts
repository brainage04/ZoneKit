plugins { alias(libs.plugins.android.library); alias(libs.plugins.kotlin.serialization) }
android {
    namespace = "io.github.brainage04.zonekit.android"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    // Also compiled into the desktop app (focusblock-shared), so nothing in it may use Android.
    sourceSets.getByName("main").kotlin.directories.add("src/jvm/kotlin")
    defaultConfig { minSdk = 26 }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
dependencies {
    api(project(":zones-core"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.play.services.location)
    api(libs.androidx.work)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
}
