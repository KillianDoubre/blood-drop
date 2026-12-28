import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Clé de signature locale, ignorée par Git. Sans elle, l'APK est signé avec la clé de debug.
val keys = Properties().apply { rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) } }

android {
    namespace = "com.blooddrop.android"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.blooddrop.android"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField("String", "TEST_ENDPOINT", "\"\"")
    }
    signingConfigs {
        if (!keys.isEmpty) create("release") {
            storeFile = rootProject.file("blood-drop.jks")
            storePassword = keys.getProperty("password")
            keyAlias = "blooddrop"
            keyPassword = keys.getProperty("password")
        }
    }
    buildFeatures { buildConfig = true }
    buildTypes {
        debug {
            // Faux Drive pour l'émulateur : gradlew assembleDebug -PfakeDrive=http://10.0.2.2:PORT
            val fake = providers.gradleProperty("fakeDrive").orNull ?: ""
            buildConfigField("String", "TEST_ENDPOINT", "\"$fake\"")
        }
        release {
            isMinifyEnabled = false
            // Son SHA-1 est celui déclaré dans Google Cloud.
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }
    testOptions { unitTests { isIncludeAndroidResources = true; all { it.systemProperty("robolectric.graphicsMode", "NATIVE") } } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.activity:activity:1.10.1")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation("androidx.work:work-runtime:2.10.1")
    implementation("com.google.android.gms:play-services-auth:22.0.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.work:work-testing:2.10.1")
}
