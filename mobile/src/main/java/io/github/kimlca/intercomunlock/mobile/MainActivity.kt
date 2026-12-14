package io.github.kimlca.intercomunlock.mobile

import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            AppTheme {
                var screen by rememberSaveable { mutableStateOf(Screen.WATCH) }
                val back = { screen = Screen.WATCH }
                when (screen) {
                    Screen.WATCH -> WatchScreen(
                        onOpenRingTest = { screen = Screen.RING_TEST },
                        onOpenInstaller = { screen = Screen.INSTALL },
                        onOpenLicenses = { screen = Screen.LICENSES },
                    )
                    Screen.RING_TEST -> {
                        BackHandler(onBack = back)
                        RingTestScreen(onBack = back)
                    }
                    Screen.INSTALL -> {
                        BackHandler(onBack = back)
                        WatchInstallScreen()
                    }
                    Screen.LICENSES -> {
                        BackHandler(onBack = back)
                        LicensesScreen(onBack = back)
                    }
                }
            }
        }
    }
}

private enum class Screen { WATCH, RING_TEST, INSTALL, LICENSES }

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val colors = when {
        Build.VERSION.SDK_INT >= 31 && dark -> dynamicDarkColorScheme(context)
        Build.VERSION.SDK_INT >= 31 -> dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = colors, content = content)
}

object BuildInfo {
    /** "0.2.1 (3, d10a5dc)": version name, version code and the commit of this build. */
    fun versionLabel(context: Context): String =
        "${versionName(context)} (${versionCode(context)}, ${BuildConfig.GIT_COMMIT})"

    fun versionName(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"

    @Suppress("DEPRECATION")
    fun versionCode(context: Context): Long {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    }
}
