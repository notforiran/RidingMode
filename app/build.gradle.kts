plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

// Release signing: personal keystore from environment (CI secrets). Falls back to the debug key.
val keystoreFile: String? = System.getenv("RIDE_KEYSTORE_FILE")?.takeIf { it.isNotBlank() }

android {
    namespace = "com.ridemode.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.ridemode.app"
        minSdk = 29
        targetSdk = 35
        versionCode = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
        versionName = "1.0.${System.getenv("GITHUB_RUN_NUMBER") ?: "0"}"
        ndk { abiFilters += "arm64-v8a" }
    }

    buildFeatures {
        compose = true
    }

    signingConfigs {
        if (keystoreFile != null) {
            create("personal") {
                storeFile = file(keystoreFile)
                storePassword = System.getenv("RIDE_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("RIDE_KEY_ALIAS")
                keyPassword = System.getenv("RIDE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (keystoreFile != null) signingConfigs.getByName("personal")
            else signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        abortOnError = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.activity.compose)
    debugImplementation(libs.androidx.compose.ui.tooling.core)

    implementation(libs.androidx.datastore.preferences)

    implementation(libs.vosk.android) {
        artifact { type = "aar" }
    }
    implementation(libs.jna) {
        artifact { type = "aar" }
    }

    implementation(libs.play.services.nearby)
    implementation(libs.concentus)
    implementation(libs.androidx.fragment)

    testImplementation(libs.junit)
}
