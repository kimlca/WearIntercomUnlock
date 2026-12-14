plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.compose) apply false
}

// Short commit of this build, shown in diagnostic reports as "0.2.2 (4, b867891)", as an extra
// check of which build is installed. "-dirty" = built with uncommitted changes.
// On GitHub Actions GITHUB_SHA is the built commit (git produced "unknown" there in 0.2.2);
// locally git is asked. verify.yml fails if the result is "unknown".
val githubSha: String? = providers.environmentVariable("GITHUB_SHA").orNull?.take(7)
val gitCommit: String = githubSha ?: providers.exec {
    commandLine("git", "rev-parse", "--short=7", "HEAD")
    isIgnoreExitValue = true
}.standardOutput.asText.get().trim().ifEmpty { "unknown" }
val gitDirty: Boolean = githubSha == null && providers.exec {
    commandLine("git", "status", "--porcelain", "--untracked-files=no")
    isIgnoreExitValue = true
}.standardOutput.asText.get().isNotBlank()
extra["gitCommit"] = gitCommit + if (gitDirty) "-dirty" else ""
