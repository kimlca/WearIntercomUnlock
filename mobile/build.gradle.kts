plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Release signing is only configured when the keystore exists (CI restores it from the
// SIGNING_KEY_BASE64 secret) and SIGNING_PASSWORD is set. Otherwise release builds stay
// unsigned and debug builds use the standard debug key, so the project always builds.
val releaseKeystore = rootProject.file("signing/release.jks")
val signingPassword: String? = System.getenv("SIGNING_PASSWORD")?.takeIf { it.isNotEmpty() }

android {
    namespace = "io.github.kimlca.intercomunlock.mobile"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        // Phone and watch app share one applicationId on purpose: the Wear OS Data Layer
        // only connects apps with the same package name and signature.
        applicationId = "io.github.kimlca.intercomunlock"
        minSdk = 26
        targetSdk = 37
        versionCode = (property("intercom.versionCode") as String).toInt()
        versionName = property("intercom.versionName") as String
    }

    signingConfigs {
        if (releaseKeystore.exists() && signingPassword != null) {
            create("release") {
                storeFile = releaseKeystore
                storePassword = signingPassword
                keyAlias = "release"
                keyPassword = signingPassword
            }
        }
    }

    buildTypes {
        getByName("release") {
            // Kept unminified: small app, readable stack traces in diagnostics.
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.play.services)
    implementation(libs.play.services.wearable)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
}
