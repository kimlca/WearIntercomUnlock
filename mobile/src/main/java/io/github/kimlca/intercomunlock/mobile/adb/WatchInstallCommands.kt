package io.github.kimlca.intercomunlock.mobile.adb

/** Runs a shell command on the connected device and returns its output. */
internal fun interface AdbShell {
    fun shell(command: String): String
}

/**
 * Shell commands used when installing the watch app over ADB. Adapted from
 * GalaxyTimerSync's WatchSetupCommands; this watch app needs no extra permissions,
 * so only the version query is left.
 */
internal object WatchInstallCommands {
    /** Same applicationId on phone and watch (Data Layer requirement). */
    const val PACKAGE = "io.github.kimlca.intercomunlock"

    data class InstalledVersion(val versionName: String?, val versionCode: Long?)

    /** Version of the installed watch app, or `null` if it is not installed. */
    fun installedVersion(shell: AdbShell): InstalledVersion? = parseVersion(shell.shell("dumpsys package $PACKAGE"))

    /**
     * Reads `versionName=` and `versionCode=` from `dumpsys package`. The versionCode
     * line looks like `versionCode=2 minSdk=33 targetSdk=36`.
     */
    internal fun parseVersion(dumpsys: String): InstalledVersion? {
        val lines = dumpsys.lineSequence().map { it.trim() }
        val name = lines.firstOrNull { it.startsWith("versionName=") }
            ?.substringAfter('=')?.trim()?.takeIf { it.isNotEmpty() }
        val code = lines.firstOrNull { it.startsWith("versionCode=") }
            ?.substringAfter('=')?.substringBefore(' ')?.trim()?.toLongOrNull()
        return if (name == null && code == null) null else InstalledVersion(name, code)
    }
}
