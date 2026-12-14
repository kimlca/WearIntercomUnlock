plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.compose) apply false
}

// Short commit of this build, shown in diagnostic reports as "0.2.1 (3, d10a5dc)". Builds with
// the same version number can differ; the commit tells them apart. "-dirty" = uncommitted changes.
val gitCommit: String = providers.exec {
    commandLine("git", "rev-parse", "--short=7", "HEAD")
    isIgnoreExitValue = true
}.standardOutput.asText.get().trim().ifEmpty { "unknown" }
val gitDirty: Boolean = providers.exec {
    commandLine("git", "status", "--porcelain", "--untracked-files=no")
    isIgnoreExitValue = true
}.standardOutput.asText.get().isNotBlank()
extra["gitCommit"] = gitCommit + if (gitDirty) "-dirty" else ""
