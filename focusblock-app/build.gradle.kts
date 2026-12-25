import java.util.Properties

plugins { alias(libs.plugins.android.application); alias(libs.plugins.compose.compiler); alias(libs.plugins.kotlin.serialization) }

val commonGitDirectory = providers.exec {
    workingDir(rootProject.projectDir)
    commandLine("git", "rev-parse", "--path-format=absolute", "--git-common-dir")
}.standardOutput.asText.get().trim()
val signingDirectory = File(commonGitDirectory).parentFile.resolve(".signing")
val signingPropertiesFile = signingDirectory.resolve("signing.properties")
val signingProperties = Properties().apply { if (signingPropertiesFile.isFile) signingPropertiesFile.inputStream().use(::load) }
fun signingProperty(name: String): String = signingProperties.getProperty(name).orEmpty()

android {
    namespace = "io.github.brainage04.focusblock"
    compileSdk = 36
    defaultConfig { applicationId = "io.github.brainage04.focusblock"; minSdk = 26; targetSdk = 36; versionCode = 1; versionName = "1.0.0" }
    signingConfigs {
        create("project") {
            storeFile = signingDirectory.resolve(signingProperty("storeFile").ifEmpty { "missing.jks" })
            storePassword = signingProperty("storePassword")
            keyAlias = signingProperty("keyAlias")
            keyPassword = signingProperty("keyPassword")
        }
    }
    buildTypes {
        debug { signingConfig = signingConfigs.getByName("project") }
        release { signingConfig = signingConfigs.getByName("project") }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    buildFeatures { compose = true }
    testOptions { unitTests.isIncludeAndroidResources = true }
}
dependencies {
    implementation(project(":zones-android"))
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.play.services.location)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
}

// Only tasks that sign need the key, so the tests and the compile run without `.signing/`.
// The locals keep the task actions free of script references, which the configuration cache cannot store.
run {
    val propertiesPath = signingPropertiesFile.absolutePath
    val keystorePath = signingDirectory.resolve(signingProperty("storeFile")).absolutePath
    tasks.matching { it.name.startsWith("validateSigning") }.configureEach {
        doFirst {
            check(File(propertiesPath).isFile) { "Missing FocusBlock signing configuration: $propertiesPath" }
            check(File(keystorePath).isFile) { "Missing FocusBlock keystore named in $propertiesPath" }
        }
    }
}
