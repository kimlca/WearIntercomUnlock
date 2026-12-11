package io.github.kimlca.intercomunlock.wear

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.VibrationEffect
import android.os.VibratorManager
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import io.github.kimlca.intercomunlock.ring.RingClient
import io.github.kimlca.intercomunlock.ring.RingException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

class WatchApp : Application() {
    lateinit var graph: WatchGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = WatchGraph(this)
    }
}

val Context.graph: WatchGraph get() = (applicationContext as WatchApp).graph

/** Thrown into [RingException.Network] when the watch has no network at all. */
class NoNetworkException : IOException("Kein Netzwerk")

/**
 * Process-wide singletons. There must be exactly one [TokenManager] per process, because its
 * mutex is what prevents parallel refreshes (Activity, service, later tile/complication/worker).
 */
class WatchGraph(private val context: Context) {
    /** Outlives activities: an unlock or refresh in flight is not cancelled by closing the UI. */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val diagnostics = WatchDiagnostics(context)
    private val client = RingClient(
        deviceModel = "Intercom Unlock (Uhr)",
        onSessionCreated = { diagnostics.add("SESSION", "Ring hat eine Session verlangt, angelegt") },
        onExchange = diagnostics::add,
    )
    private val store = EncryptedCredentialStore(context) { diagnostics.add("SPEICHER", it) }
    val tokens = TokenManager(store, client, log = diagnostics::add)

    private val statusPrefs = context.getSharedPreferences("status", Context.MODE_PRIVATE)

    val appVersion: String by lazy {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        "${info.versionName} (${info.longVersionCode})"
    }

    private var inFlight: Deferred<UnlockResult>? = null

    /**
     * Starts an unlock, or joins the one already running (double tap, tile + activity), so the
     * door is not opened twice for one intent.
     */
    @Synchronized
    fun unlockAsync(trigger: String): Deferred<UnlockResult> {
        inFlight?.takeIf { it.isActive }?.let { return it }
        return appScope.async { performUnlock(trigger) }.also { inFlight = it }
    }

    @SuppressLint("ApplySharedPref")
    private suspend fun performUnlock(trigger: String): UnlockResult {
        diagnostics.add("UNLOCK", "Gestartet ($trigger), Netzwerk: ${networkDescription()}")
        val result = if (!hasNetwork()) {
            UnlockResult.Failed(RingException.Network(NoNetworkException()))
        } else {
            tokens.unlock()
        }
        val (resultText, error) = when (result) {
            is UnlockResult.Success -> "OK" to null
            UnlockResult.NotPaired -> "NICHT_GEKOPPELT" to null
            UnlockResult.NeedsRepairing -> "NEU_EINRICHTEN" to "Ring hat die Anmeldung abgelehnt"
            is UnlockResult.Failed -> "FEHLER ${result.error.javaClass.simpleName}" to result.error.message
        }
        diagnostics.add(
            "UNLOCK",
            "Ergebnis: $resultText" + ((result as? UnlockResult.Success)?.let { ", result.code=${it.resultCode}" } ?: ""),
        )
        // commit(): we are on Dispatchers.IO and want the status on disk before reporting it.
        statusPrefs.edit()
            .putLong(KEY_LAST_UNLOCK_AT, System.currentTimeMillis())
            .putString(KEY_LAST_UNLOCK_RESULT, resultText)
            .apply { if (error != null) putString(KEY_LAST_ERROR, error) else remove(KEY_LAST_ERROR) }
            .commit()
        appScope.launch { publishStatus() }
        return result
    }

    suspend fun status(): WatchStatus {
        val credentials = tokens.current()
        return WatchStatus(
            paired = credentials != null,
            deviceName = credentials?.deviceName,
            lastUnlockAt = statusPrefs.getLong(KEY_LAST_UNLOCK_AT, 0).takeIf { it > 0 },
            lastUnlockResult = statusPrefs.getString(KEY_LAST_UNLOCK_RESULT, null),
            lastError = statusPrefs.getString(KEY_LAST_ERROR, null),
            refreshTokenRenewedAt = credentials?.refreshTokenRenewedAt,
            accessTokenExpiresAt = credentials?.accessTokenExpiresAt,
            needsRepairing = credentials?.needsRepairing == true,
            appVersion = appVersion,
            updatedAt = System.currentTimeMillis(),
        )
    }

    /** Writes `/status` for the phone. Best effort: the phone may be out of reach. */
    suspend fun publishStatus() {
        val status = status()
        val request = PutDataMapRequest.create(WearProtocol.PATH_STATUS).apply {
            dataMap.putString(WearProtocol.STATUS_KEY, WearProtocol.json.encodeToString(WatchStatus.serializer(), status))
        }.asPutDataRequest().setUrgent()
        val ok = withTimeoutOrNull(5_000) {
            runCatching { Wearable.getDataClient(context).putDataItem(request).await() }.isSuccess
        }
        if (ok != true) diagnostics.add("STATUS", "Status an Handy nicht gesendet (${if (ok == null) "Timeout" else "Fehler"})")
    }

    suspend fun buildReport(): String =
        diagnostics.buildReport(appVersion, status(), tokens.current(), networkDescription())

    fun hasNetwork(): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun networkDescription(): String {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "keins"
        val transport = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WLAN"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "LTE"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "Bluetooth (Handy)"
            else -> "anderes"
        }
        val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        return "$transport${if (validated) "" else ", nicht validiert"}"
    }

    fun vibrate(success: Boolean) {
        val vibrator = context.getSystemService(VibratorManager::class.java).defaultVibrator
        val effect = if (success) {
            // short-short
            VibrationEffect.createWaveform(longArrayOf(0, 60, 120, 60), -1)
        } else {
            // long
            VibrationEffect.createOneShot(700, VibrationEffect.DEFAULT_AMPLITUDE)
        }
        vibrator.vibrate(effect)
    }

    private companion object {
        const val KEY_LAST_UNLOCK_AT = "last_unlock_at"
        const val KEY_LAST_UNLOCK_RESULT = "last_unlock_result"
        const val KEY_LAST_ERROR = "last_error"
    }
}
