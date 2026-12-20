import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.overlaycontroller"
    compileSdk = 37
    defaultConfig {
        applicationId = "dev.overlaycontroller"
        minSdk = 28 // receiver runs on Android 9 (stage 4); the tap hook needs API 33 and is disabled below it
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
    // Release signing: a key kept outside the repository. Without the file the release APK is built unsigned.
    val keyFile = file(providers.gradleProperty("ovc.signing").getOrElse(
        "${System.getProperty("user.home")}/.android-keys/overlay-video-controller.properties"))
    val release = if (keyFile.exists()) signingConfigs.create("release") {
        val k = Properties().apply { keyFile.inputStream().use { load(it) } }
        storeFile = file(k.getProperty("storeFile"))
        storePassword = k.getProperty("storePassword")
        keyAlias = k.getProperty("keyAlias")
        keyPassword = k.getProperty("keyPassword")
    } else null
    buildTypes { getByName("release") { signingConfig = release } }
}

kotlin { jvmToolchain(17) }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.material3:material3")
    testImplementation("junit:junit:4.13.2")
}
