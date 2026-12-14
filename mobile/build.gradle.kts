plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Release signing is only configured when the keystore exists (CI restores it from the
// SIGNING_KEY_BASE64 secret) and SIGNING_PASSWORD is set. Otherwise release builds stay
// unsigned and debug builds use the standard debug key, so the project always builds.
val releaseKeystore = rootProject.file("signing/release.jks")
val signingPassword: String? = System.getenv("SIGNING_PASSWORD")?.takeIf { it.isNotEmpty() }

/**
 * Copies the watch APK of the same build type into the phone app's assets as `watch.apk`.
 * The phone installs it on the watch over ADB (Wireless debugging): the repo is private, so
 * the phone cannot download it from a release, and both apps always share one version.
 */
abstract class EmbedWatchApk : DefaultTask() {
    @get:InputDirectory
    abstract val watchApkDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val apks = watchApkDir.get().asFile.listFiles { file -> file.extension == "apk" }.orEmpty()
        val apk = apks.singleOrNull() ?: throw GradleException("Expected one watch APK, found ${apks.map { it.name }}")
        val target = outputDir.get().asFile
        target.deleteRecursively()
        target.mkdirs()
        apk.copyTo(target.resolve("watch.apk"))
    }
}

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
        // 36, not 37: Android 17 can gate local-network access (mDNS, sockets to the watch) behind a new
        // permission for apps targeting it. GalaxyTimerSync (target 35) works on the same phone.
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
            // Kept unminified: small app, readable stack traces in diagnostics.
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    lint {
        // targetSdk is deliberately 36 (see defaultConfig).
        disable += "OldTargetApi"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

/** Copies LICENSE, README (additional permission) and third-party notices into assets/licenses/. */
abstract class CopyLicenses : DefaultTask() {
    @get:InputFiles
    abstract val files: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val target = outputDir.get().asFile.resolve("licenses")
        target.deleteRecursively()
        target.mkdirs()
        files.forEach { it.copyTo(target.resolve(it.name)) }
    }
}

val copyLicenses = tasks.register<CopyLicenses>("copyLicenses") {
    files.from(
        rootProject.file("LICENSE"),
        rootProject.file("README.md"),
        rootProject.file("THIRD_PARTY_NOTICES.md"),
        rootProject.file("LICENSES/Apache-2.0.txt"),
    )
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(copyLicenses, CopyLicenses::outputDir)
        val buildType = variant.buildType ?: return@onVariants
        val capitalized = buildType.replaceFirstChar { it.uppercase() }
        val embed = tasks.register<EmbedWatchApk>("embedWatchApk$capitalized") {
            dependsOn(":wear:assemble$capitalized")
            watchApkDir.set(rootProject.layout.projectDirectory.dir("wear/build/outputs/apk/$buildType"))
        }
        variant.sources.assets?.addGeneratedSourceDirectory(embed, EmbedWatchApk::outputDir)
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

    testImplementation(libs.junit4)
}
