plugins {
    alias(libs.plugins.android.application)
}

// Same signing setup as :mobile. Phone and watch app must be signed with the same key,
// otherwise the Data Layer does not connect them.
val releaseKeystore = rootProject.file("signing/release.jks")
val signingPassword: String? = System.getenv("SIGNING_PASSWORD")?.takeIf { it.isNotEmpty() }

android {
    namespace = "io.github.kimlca.intercomunlock.wear"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        // Same applicationId as the phone app on purpose (Data Layer requirement).
        applicationId = "io.github.kimlca.intercomunlock"
        // Wear OS 4 = API 33.
        minSdk = 33
        targetSdk = 36
        versionCode = (property("intercom.versionCode") as String).toInt()
        versionName = property("intercom.versionName") as String
        buildConfigField("String", "GIT_COMMIT", "\"${rootProject.extra["gitCommit"]}\"")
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
            // R8 keeps the APK small for the install over ADB/Bluetooth. No obfuscation, so
            // class names in diagnostic reports stay readable.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }

    buildFeatures {
        buildConfig = true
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
    implementation(libs.datastore.preferences)
    implementation(libs.work.runtime)
}
