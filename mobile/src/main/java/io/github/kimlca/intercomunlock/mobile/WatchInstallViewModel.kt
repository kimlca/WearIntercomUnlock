package io.github.kimlca.intercomunlock.mobile

import android.app.Application
import android.content.Context
import android.os.Build
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.kimlca.intercomunlock.mobile.adb.AdbClient
import io.github.kimlca.intercomunlock.mobile.adb.AdbDiscovery
import io.github.kimlca.intercomunlock.mobile.adb.AdbIdentity
import io.github.kimlca.intercomunlock.mobile.adb.AdbPairing
import io.github.kimlca.intercomunlock.mobile.adb.WatchInstallCommands
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.util.concurrent.Executors

/**
 * Installs the watch app over Wireless debugging, without a computer. Ported from
 * GalaxyTimerSync's WatchSetupActivity (5cd6170): the watch is found via mDNS, the user types
 * the pairing code once, then "Uhr-App installieren" streams the watch APK that ships inside
 * this phone app (assets/watch.apk, same version) to `cmd package install`.
 */
internal class WatchInstallViewModel(application: Application) : AndroidViewModel(application) {

    enum class Link { SEARCHING, PAIRING, CHECKING, CONNECTED, NOT_PAIRED, UNREACHABLE }

    data class UiState(
        /** Pairing needs SSLSockets.exportKeyingMaterial (API 31). */
        val supported: Boolean = Build.VERSION.SDK_INT >= 31,
        val endpoints: List<AdbDiscovery.Endpoint> = emptyList(),
        val selectedHost: String? = null,
        val link: Link = Link.SEARCHING,
        val linkDetail: String? = null,
        val busy: Boolean = false,
        /** 0..100 while installing, null otherwise. */
        val progress: Int? = null,
        val lines: List<String> = emptyList(),
    ) {
        val hosts: List<String> get() = endpoints.map { it.host }.distinct()

        fun endpoint(kind: AdbDiscovery.Kind): AdbDiscovery.Endpoint? =
            endpoints.filter { it.kind == kind }.let { list -> list.firstOrNull { it.host == selectedHost } ?: list.singleOrNull() }

        val pairing get() = endpoint(AdbDiscovery.Kind.PAIRING)
        val connect get() = endpoint(AdbDiscovery.Kind.CONNECT)
    }

    private val app = application
    private val prefs = application.getSharedPreferences("watch_install", Context.MODE_PRIVATE)
    private val identity by lazy { AdbIdentity.loadOrCreate(File(application.filesDir, "adb")) }

    /** All ADB work is blocking and runs one at a time. */
    private val executor = Executors.newSingleThreadExecutor()
    private val adbDispatcher = executor.asCoroutineDispatcher()

    private val _state = MutableStateFlow(UiState(selectedHost = prefs.getString(PREF_HOST, null)))
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val discovery = AdbDiscovery(application) { found ->
        _state.update { it.copy(endpoints = found) }
        onEndpointsChanged()
    }

    /** Address of the connect port that was last checked, so each one is checked once. */
    private var checkedAddress: String? = null
    /** Bumped whenever a running check's answer would be outdated. */
    private var checkGeneration = 0

    /** mDNS discovery only while the screen is visible. */
    fun startDiscovery() {
        if (state.value.supported) discovery.start()
        onEndpointsChanged()
    }

    fun stopDiscovery() {
        discovery.stop()
        checkedAddress = null
        checkGeneration++
        _state.update { it.copy(endpoints = emptyList()) }
    }

    fun select(host: String) {
        _state.update { it.copy(selectedHost = host) }
        onEndpointsChanged()
    }

    /** Tap on the connection indicator: check again. */
    fun recheck() {
        checkedAddress = null
        onEndpointsChanged()
    }

    private fun onEndpointsChanged() {
        val s = state.value
        if (s.selectedHost !in s.hosts && s.hosts.size == 1) _state.update { it.copy(selectedHost = s.hosts.first()) }
        val current = state.value
        val connect = current.connect
        when {
            connect == null -> {
                checkedAddress = null
                checkGeneration++
                showLink(if (current.pairing != null) Link.PAIRING else Link.SEARCHING)
            }
            connect.address != checkedAddress && !current.busy -> checkConnection(connect)
        }
    }

    // ------------------------------------------------------------------ actions

    fun pair(code: String) {
        if (Build.VERSION.SDK_INT < 31) return
        val endpoint = state.value.pairing ?: return
        if (code.length != 6 || state.value.busy) return
        setBusy(true)
        append("Kopple mit ${endpoint.address} …")
        viewModelScope.launch {
            try {
                withContext(adbDispatcher) {
                    AdbPairing.pair(endpoint.host, endpoint.port, code, identity, deviceName())
                }
                prefs.edit { putString(PREF_HOST, endpoint.host) }
                _state.update { it.copy(selectedHost = endpoint.host) }
                append("Gekoppelt. Die Uhr zeigt „$PAIRING_NAME“ unter den gekoppelten Geräten.")
                PhoneLog.add("ADB", "Kopplung mit der Uhr erfolgreich")
                if (state.value.connect == null) append("Warte auf den Verbindungsport der Uhr …")
                checkedAddress = null
            } catch (e: AdbPairing.WrongCodeException) {
                append("Code falsch oder abgelaufen. Auf der Uhr erneut „Neues Gerät koppeln“ öffnen.")
                PhoneLog.add("ADB", "Kopplung: Code falsch oder abgelaufen")
            } catch (e: Exception) {
                append("Koppeln fehlgeschlagen: ${describe(e)}")
                PhoneLog.add("ADB", "Kopplung fehlgeschlagen: ${e.javaClass.simpleName}")
            } finally {
                setBusy(false)
                onEndpointsChanged()
            }
        }
    }

    fun installWatchApp() {
        val endpoint = state.value.connect ?: return
        if (state.value.busy) return
        setBusy(true)
        checkGeneration++
        append("Verbinde mit ${endpoint.address} …")
        viewModelScope.launch {
            try {
                withContext(adbDispatcher) {
                    AdbClient.connect(endpoint.host, endpoint.port, identity).use { adb ->
                        ui { connected(endpoint, adb.model); append("Verbunden mit ${adb.model ?: "der Uhr"}.") }
                        install(adb)
                    }
                }
                append("Fertig. Auf der Uhr „Debugging über WLAN“ jetzt wieder ausschalten, das spart Akku.")
            } catch (e: AdbClient.NotPairedException) {
                append("Die Uhr kennt dieses Handy noch nicht. Auf der Uhr „Neues Gerät koppeln“ öffnen und den Code eingeben.")
                checkedAddress = endpoint.address
                showLink(Link.NOT_PAIRED, endpoint.address)
                PhoneLog.add("ADB", "Installation: Uhr kennt das Handy nicht (nicht gekoppelt)")
            } catch (e: Exception) {
                append("Fehlgeschlagen: ${describe(e)}")
                PhoneLog.add("ADB", "Installation fehlgeschlagen: ${e.javaClass.simpleName}")
                // Check again whether the connection itself still works.
                checkedAddress = null
            } finally {
                _state.update { it.copy(progress = null) }
                setBusy(false)
                onEndpointsChanged()
            }
        }
    }

    /** Streams assets/watch.apk to the watch. Runs on [adbDispatcher]. */
    private suspend fun install(adb: AdbClient) {
        val before = WatchInstallCommands.installedVersion(adb)
        val own = "${BuildInfo.versionName(app)} (${BuildInfo.versionCode(app)})"
        ui {
            append(if (before == null) "Uhr-App ist noch nicht installiert." else "Auf der Uhr: ${before.versionName} (${before.versionCode}).")
            append("Installiere $own …")
        }
        PhoneLog.add("ADB", "Installiere Uhr-App $own, vorher ${before?.let { "${it.versionName} (${it.versionCode})" } ?: "nicht installiert"}")
        val apk = File(app.cacheDir, "watch-adb.apk")
        try {
            app.assets.open(WATCH_APK_ASSET).use { input -> apk.outputStream().use { input.copyTo(it) } }
            val size = apk.length()
            ui { _state.update { it.copy(progress = 0) } }
            var lastPercent = -1
            val answer = apk.inputStream().use { input ->
                adb.install(input, size) { sent ->
                    val percent = (sent * 100 / size).toInt()
                    if (percent != lastPercent) {
                        lastPercent = percent
                        ui { _state.update { it.copy(progress = percent) } }
                    }
                }
            }
            if (!answer.startsWith("Success")) {
                // The installer's answer names the reason, e.g. INSTALL_FAILED_UPDATE_INCOMPATIBLE
                // (different signature) or INSTALL_FAILED_VERSION_DOWNGRADE.
                PhoneLog.add("ADB", "Installation abgelehnt: ${answer.lineSequence().first().take(160)}")
                throw IllegalStateException("Installation abgelehnt: $answer")
            }
            val after = WatchInstallCommands.installedVersion(adb)
            PhoneLog.add("ADB", "Uhr-App installiert, jetzt ${after?.versionName} (${after?.versionCode})")
            ui { append("✓ Uhr-App ${after?.versionName ?: ""} installiert. Jetzt auf dem Startbildschirm „Uhr koppeln“.") }
        } finally {
            apk.delete()
        }
    }

    // ------------------------------------------------------------------ connection

    /**
     * Opens a short ADB connection to [endpoint] and closes it again, to show whether
     * the paired connection works. Runs once per connect port, after pairing and on tap.
     */
    private fun checkConnection(endpoint: AdbDiscovery.Endpoint) {
        checkedAddress = endpoint.address
        val generation = ++checkGeneration
        showLink(Link.CHECKING, endpoint.address)
        viewModelScope.launch {
            val (link, model) = withContext(adbDispatcher) {
                try {
                    AdbClient.connect(endpoint.host, endpoint.port, identity, readTimeoutMs = CHECK_TIMEOUT_MS)
                        .use { adb -> Link.CONNECTED to adb.model }
                } catch (e: AdbClient.NotPairedException) {
                    Link.NOT_PAIRED to null
                } catch (e: Exception) {
                    Link.UNREACHABLE to null
                }
            }
            if (generation != checkGeneration) return@launch
            if (link == Link.CONNECTED) connected(endpoint, model) else showLink(link, endpoint.address)
        }
    }

    private fun connected(endpoint: AdbDiscovery.Endpoint, model: String?) {
        checkedAddress = endpoint.address
        checkGeneration++
        showLink(Link.CONNECTED, "${model ?: "Uhr"} · ${endpoint.address}")
    }

    private fun showLink(link: Link, detail: String? = null) {
        _state.update { it.copy(link = link, linkDetail = detail) }
    }

    // ------------------------------------------------------------------ helpers

    private fun setBusy(value: Boolean) = _state.update { it.copy(busy = value) }

    private fun append(line: String) = _state.update { it.copy(lines = it.lines + line) }

    /** Runs [block] on the main thread (posted in order), like runOnUiThread in the original. */
    private fun ui(block: () -> Unit) {
        viewModelScope.launch { block() }
    }

    private fun deviceName(): String = "$PAIRING_NAME@${Build.MODEL.replace(' ', '_')}"

    private fun describe(error: Exception): String = when (error) {
        // Seen right after switching on Wireless debugging: the watch's Wi-Fi or screen
        // was still asleep. A second try usually works.
        is SocketTimeoutException, is ConnectException, is NoRouteToHostException ->
            "Die Uhr antwortet nicht. Bildschirm der Uhr anlassen, kurz warten und erneut versuchen."
        else -> error.message ?: error.javaClass.simpleName
    }

    override fun onCleared() {
        discovery.stop()
        executor.shutdown()
    }

    private companion object {
        const val PREF_HOST = "paired_host"
        const val PAIRING_NAME = "IntercomUnlock"
        const val CHECK_TIMEOUT_MS = 8_000
        const val WATCH_APK_ASSET = "watch.apk"
    }
}
