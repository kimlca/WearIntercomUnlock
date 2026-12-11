import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Interactive JVM debug tool for RingClient: login incl. 2FA, device list, refresh, unlock.
// Run:  ./gradlew :ringcli:installDist && ringcli/build/install/ringcli/bin/ringcli
// (running the start script directly hides the password input; `gradlew run` would echo it)
plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":shared"))
}

application {
    mainClass.set("io.github.kimlca.intercomunlock.ringcli.MainKt")
}

tasks.named<JavaExec>("run") {
    standardInput = System.`in`
}
