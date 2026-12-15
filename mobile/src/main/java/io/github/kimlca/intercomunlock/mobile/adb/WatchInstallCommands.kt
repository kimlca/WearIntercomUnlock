package io.github.kimlca.intercomunlock.mobile.adb

/** Runs a shell command on the connected device and returns its output. */
internal fun interface AdbShell {
    fun shell(command: String): String
}

/**
 * Shell commands used when installing the watch app over ADB. Adapted from
 * GalaxyTimerSync's WatchSetupCommands: version query plus the two grants the watch's
 * self-update needs (notification for the install confirmation, permission to install
 * its own update). Both can only be granted by the user or over ADB.
 */
internal object WatchInstallCommands {
    /** Same applicationId on phone and watch (Data Layer requirement). */
    const val PACKAGE = "io.github.kimlca.intercomunlock"

    data class InstalledVersion(val versionName: String?, val versionCode: Long?)

    /** Version of the installed watch app, or `null` if it is not installed. */
    fun installedVersion(shell: AdbShell): InstalledVersion? = parseVersion(shell.shell("dumpsys package $PACKAGE"))

    /** A permission the watch app gets over ADB after installing. */
    enum class Grant(val command: String) {
        NOTIFICATIONS("pm grant $PACKAGE android.permission.POST_NOTIFICATIONS"),
        INSTALLS("appops set $PACKAGE REQUEST_INSTALL_PACKAGES allow"),
    }

    /**
     * Runs [grant]. `pm grant` and `appops set` print nothing on success; any output is
     * the error. Returns `null` on success, else the first line of the error.
     */
    fun grant(shell: AdbShell, grant: Grant): String? = grantError(shell.shell(grant.command))

    internal fun grantError(output: String): String? =
        output.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }?.take(160)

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
