package io.github.kimlca.intercomunlock.mobile.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WatchInstallCommandsTest {
    @Test
    fun `parses version from dumpsys package`() {
        val dumpsys = """
            Packages:
              Package [io.github.kimlca.intercomunlock] (1a2b3c):
                userId=10123
                versionCode=2 minSdk=33 targetSdk=36
                versionName=0.2.0
        """.trimIndent()
        assertEquals(WatchInstallCommands.InstalledVersion("0.2.0", 2), WatchInstallCommands.parseVersion(dumpsys))
    }

    @Test
    fun `not installed`() {
        assertNull(WatchInstallCommands.parseVersion("Unable to find package: io.github.kimlca.intercomunlock\n"))
    }

    @Test
    fun `queries the right package`() {
        var command = ""
        WatchInstallCommands.installedVersion { command = it; "" }
        assertEquals("dumpsys package io.github.kimlca.intercomunlock", command)
    }
}
