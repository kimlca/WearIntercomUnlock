package io.github.kimlca.intercomunlock.mobile

import android.app.Application
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import io.github.kimlca.intercomunlock.diagnostics.DiagnosticReport
import io.github.kimlca.intercomunlock.ring.LoginResult
import io.github.kimlca.intercomunlock.ring.RingClient
import io.github.kimlca.intercomunlock.ring.RingException
import io.github.kimlca.intercomunlock.ring.RingIntercom
import io.github.kimlca.intercomunlock.ring.RingTokens
import io.github.kimlca.intercomunlock.ring.TwoFactorMethod
import io.github.kimlca.intercomunlock.wear.DiagnosticsReply
import io.github.kimlca.intercomunlock.wear.PairingAck
import io.github.kimlca.intercomunlock.wear.PairingPayload
import io.github.kimlca.intercomunlock.wear.RequestId
import io.github.kimlca.intercomunlock.wear.UnlockTestResult
import io.github.kimlca.intercomunlock.wear.WatchStatus
import io.github.kimlca.intercomunlock.wear.WearProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Watch screen: pairing (login on the phone, tokens to the watch), watch status, unlock test
 * via the watch, watch diagnostics report.
 *
 * Tokens and password exist only in memory during pairing and are dropped after the watch
 * acknowledged (or when the user cancels / the ViewModel is cleared).
 */
class WatchViewModel(application: Application) : AndroidViewModel(application) {

    enum class PairingStep { IDLE, CREDENTIALS, CODE, CHOOSE_INTERCOM }

    data class UiState(
        val watchNode: String? = null,
        val watchStatus: WatchStatus? = null,
        val pairingStep: PairingStep = PairingStep.IDLE,
        val twoFactor: LoginResult.TwoFactorRequired? = null,
        val intercoms: List<RingIntercom> = emptyList(),
        val busy: Boolean = false,
        val status: String? = null,
        val statusIsError: Boolean = false,
    )

    private val app = application
    private val log = PhoneLog.log
    private val client = RingClient(
        deviceModel = "Intercom Unlock (Uhr)",
        onExchange = PhoneLog::add,
    )
    private val messageClient = Wearable.getMessageClient(application)
    private val dataClient = Wearable.getDataClient(application)
    private val capabilityClient = Wearable.getCapabilityClient(application)
    private val nodeClient = Wearable.getNodeClient(application)

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    // Pairing secrets, memory only.
    private var email: String? = null
    private var password: String? = null
    private var lastCode: String? = null
    private var hardwareId: String? = null
    private var tokens: RingTokens? = null
    private var tokensObtainedAt = 0L

    private var lastWatchReport: String? = null

    /** Replies from the watch, keyed by pairingId / requestId. */
    private val pending = ConcurrentHashMap<String, CompletableDeferred<ByteArray>>()

    private val messageListener = MessageClient.OnMessageReceivedListener { event ->
        val id = runCatching {
            when (event.path) {
                WearProtocol.PATH_PAIRING_ACK -> WearProtocol.decode(PairingAck.serializer(), event.data).pairingId
                WearProtocol.PATH_UNLOCK_TEST_RESULT -> WearProtocol.decode(UnlockTestResult.serializer(), event.data).requestId
                WearProtocol.PATH_DIAGNOSTICS_REPORT -> WearProtocol.decode(DiagnosticsReply.serializer(), event.data).requestId
                else -> null
            }
        }.getOrNull()
        id?.let { pending.remove(it)?.complete(event.data) }
    }

    private val dataListener = DataClient.OnDataChangedListener { events ->
        events.forEach { event ->
            if (event.type == DataEvent.TYPE_CHANGED && event.dataItem.uri.path == WearProtocol.PATH_STATUS) {
                parseStatus(DataMapItem.fromDataItem(event.dataItem).dataMap.getString(WearProtocol.STATUS_KEY))
                    ?.let { status -> _state.update { it.copy(watchStatus = status) } }
            }
        }
        events.release()
    }

    init {
        messageClient.addListener(messageListener)
        dataClient.addListener(dataListener)
        record("APP", "Handy ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
        refreshWatch()
    }

    // ---------------------------------------------------------------------------------------------
    // Watch connection and status
    // ---------------------------------------------------------------------------------------------

    fun refreshWatch() {
        viewModelScope.launch {
            val found = findWatchWithSource()
            val node = found?.first
            _state.update { it.copy(watchNode = node?.displayName) }
            val status = runCatching {
                val items = dataClient.dataItems.await()
                try {
                    items.firstOrNull { it.uri.path == WearProtocol.PATH_STATUS }
                        ?.let { DataMapItem.fromDataItem(it).dataMap.getString(WearProtocol.STATUS_KEY) }
                } finally {
                    items.release()
                }
            }.getOrNull()?.let(::parseStatus)
            if (status != null) _state.update { it.copy(watchStatus = status) }
            record(
                "UHR",
                when {
                    found == null -> "Keine Uhr erreichbar (weder Capability noch verbundene Uhr)"
                    found.second -> "Uhr erreichbar: ${node!!.displayName} (Capability)"
                    else -> "Uhr verbunden: ${node!!.displayName}, meldet aber keine Capability (App fehlt oder Play-Dienste noch nicht synchron)"
                },
            )
        }
    }

    private suspend fun findWatch(): Node? = findWatchWithSource()?.first

    /**
     * The reachable watch with our app installed (prefers a directly connected one), and whether
     * it was found by its capability. Falls back to the directly connected node: if the watch
     * does not announce the capability (e.g. resource stripped, Play services not yet synced),
     * messages still reach our app there, and other nodes simply drop them.
     */
    private suspend fun findWatchWithSource(): Pair<Node, Boolean>? {
        val byCapability = runCatching {
            capabilityClient.getCapability(WearProtocol.CAPABILITY_WATCH, CapabilityClient.FILTER_REACHABLE).await().nodes
        }.getOrNull().orEmpty()
        (byCapability.firstOrNull { it.isNearby } ?: byCapability.firstOrNull())?.let { return it to true }
        val connected = runCatching { nodeClient.connectedNodes.await() }.getOrNull().orEmpty()
        return connected.firstOrNull { it.isNearby }?.let { it to false }
    }

    private fun parseStatus(json: String?): WatchStatus? =
        json?.let { runCatching { WearProtocol.json.decodeFromString(WatchStatus.serializer(), it) }.getOrNull() }

    // ---------------------------------------------------------------------------------------------
    // Pairing
    // ---------------------------------------------------------------------------------------------

    fun startPairing() {
        clearSecrets()
        _state.update { it.copy(pairingStep = PairingStep.CREDENTIALS, intercoms = emptyList(), twoFactor = null) }
        setStatus("Mit deinem Ring-Konto anmelden. Die Anmeldung gilt danach nur für die Uhr.")
    }

    fun cancelPairing() {
        record("KOPPLUNG", "Abgebrochen, Tokens verworfen")
        clearSecrets()
        _state.update { it.copy(pairingStep = PairingStep.IDLE, intercoms = emptyList(), twoFactor = null) }
        setStatus("Kopplung abgebrochen.")
    }

    fun login(email: String, password: String) {
        if (email.isBlank() || password.isEmpty()) {
            setStatus("Bitte E-Mail und Passwort eingeben.", error = true)
            return
        }
        this.email = email.trim()
        this.password = password
        // A fresh hardware ID per pairing: Ring binds the tokens to it, and only the watch uses it.
        val id = RingClient.newHardwareId().also { hardwareId = it }
        run("Anmeldung") {
            record("KOPPLUNG", "Login gestartet, hardware_id=$id")
            handleLogin(client.login(this.email!!, password, id))
        }
    }

    fun submitCode(code: String) {
        val email = email
        val password = password
        val id = hardwareId
        val trimmed = code.trim()
        if (email == null || password == null || id == null) return startPairing()
        if (trimmed.isEmpty()) return setStatus("Bitte den 2FA-Code eingeben.", error = true)
        lastCode = trimmed
        run("2FA") {
            record("KOPPLUNG", "Login mit 2FA-Code (${trimmed.length} Zeichen)")
            handleLogin(client.login(email, password, id, trimmed))
        }
    }

    fun requestNewCode() {
        val email = email ?: return
        val password = password ?: return
        val id = hardwareId ?: return
        run("Neuer Code") {
            record("KOPPLUNG", "Neuer 2FA-Code angefordert")
            handleLogin(client.login(email, password, id))
        }
    }

    private suspend fun handleLogin(result: LoginResult) {
        when (result) {
            is LoginResult.TwoFactorRequired -> {
                record("KOPPLUNG", "2FA erforderlich: ${result.method ?: "unbekannt"}")
                _state.update { it.copy(pairingStep = PairingStep.CODE, twoFactor = result) }
                setStatus("Code eingeben: ${describe(result)}")
            }
            is LoginResult.Success -> {
                tokens = result.tokens
                tokensObtainedAt = System.currentTimeMillis()
                // The password is not needed any more.
                password = null
                record("KOPPLUNG", "Login OK, Access-Token gültig ${result.tokens.expiresInSeconds} s")
                // Device list with the access token only, no refresh (the watch owns the refresh token).
                val intercoms = client.listIntercoms(result.tokens.accessToken, hardwareId!!)
                record("KOPPLUNG", "Intercoms: " + intercoms.joinToString { "'${it.name}' id=${it.id} ${it.kind}" }.ifEmpty { "keine" })
                _state.update { it.copy(pairingStep = PairingStep.CHOOSE_INTERCOM, intercoms = intercoms, twoFactor = null) }
                setStatus(
                    if (intercoms.isEmpty()) "Keine Intercoms im Ring-Konto gefunden." else "Intercom für die Uhr auswählen.",
                    error = intercoms.isEmpty(),
                )
            }
        }
    }

    fun pairWith(intercom: RingIntercom) {
        val tokens = tokens ?: return startPairing()
        val id = hardwareId ?: return startPairing()
        run("Kopplung") {
            val node = findWatch()
            if (node == null) {
                record("KOPPLUNG", "Keine Uhr erreichbar")
                setStatus("Keine Uhr erreichbar. Ist die Uhr-App installiert und die Uhr verbunden?", error = true)
                return@run
            }
            val payload = PairingPayload(
                pairingId = UUID.randomUUID().toString(),
                refreshToken = tokens.refreshToken,
                accessToken = tokens.accessToken,
                accessTokenExpiresAt = tokensObtainedAt + tokens.expiresInSeconds * 1000,
                hardwareId = id,
                deviceId = intercom.id,
                deviceName = intercom.name,
            )
            record("KOPPLUNG", "Sende an '${node.displayName}' (${payload.pairingId.take(8)}), Intercom '${intercom.name}'")
            val reply = request(node, WearProtocol.PATH_PAIRING, payload.pairingId,
                WearProtocol.encode(PairingPayload.serializer(), payload), ACK_TIMEOUT_MS)
            val ack = reply?.let { WearProtocol.decode(PairingAck.serializer(), it) }
            when {
                ack == null -> {
                    record("KOPPLUNG", "Keine Bestätigung der Uhr innerhalb ${ACK_TIMEOUT_MS / 1000} s")
                    setStatus("Die Uhr hat nicht bestätigt. Bitte „Erneut senden“ oder neu koppeln.", error = true)
                }
                !ack.success -> {
                    record("KOPPLUNG", "Uhr meldet Fehler: ${ack.error}")
                    setStatus("Uhr meldet: ${ack.error ?: "Fehler"}", error = true)
                }
                else -> {
                    record("KOPPLUNG", "Uhr hat bestätigt, Tokens auf dem Handy gelöscht")
                    clearSecrets()
                    _state.update { it.copy(pairingStep = PairingStep.IDLE, intercoms = emptyList()) }
                    setStatus("Gekoppelt: Die Uhr öffnet jetzt '${intercom.name}'.")
                    refreshWatch()
                }
            }
        }
    }

    fun unpairWatch() {
        run("Entkoppeln") {
            val node = findWatch() ?: return@run setStatus("Keine Uhr erreichbar.", error = true)
            val requestId = UUID.randomUUID().toString()
            messageClient.sendMessage(node.id, WearProtocol.PATH_UNPAIR,
                WearProtocol.encode(RequestId.serializer(), RequestId(requestId))).await()
            record("UHR", "Kopplung auf der Uhr gelöscht")
            setStatus("Kopplung auf der Uhr gelöscht.")
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Tests and diagnostics
    // ---------------------------------------------------------------------------------------------

    fun unlockViaWatch() {
        run("Öffnen über Uhr") {
            val node = findWatch() ?: return@run setStatus("Keine Uhr erreichbar.", error = true)
            val requestId = UUID.randomUUID().toString()
            record("TEST", "Öffnen über die Uhr angefordert")
            val reply = request(node, WearProtocol.PATH_UNLOCK_TEST, requestId,
                WearProtocol.encode(RequestId.serializer(), RequestId(requestId)), TEST_TIMEOUT_MS)
            val result = reply?.let { WearProtocol.decode(UnlockTestResult.serializer(), it) }
            if (result == null) {
                record("TEST", "Keine Antwort der Uhr")
                setStatus("Keine Antwort der Uhr.", error = true)
            } else {
                record("TEST", "Uhr: ${if (result.success) "OK" else "FEHLER"} ${result.message}")
                setStatus(result.message, error = !result.success)
            }
        }
    }

    /** Requests the watch report and returns phone + watch report as one text (null on failure). */
    suspend fun fetchCombinedReport(): String {
        val node = findWatch()
        if (node == null) {
            record("DIAGNOSE", "Keine Uhr erreichbar, nur Handy-Bericht")
        } else {
            val requestId = UUID.randomUUID().toString()
            record("DIAGNOSE", "Uhr-Bericht angefordert")
            val reply = request(node, WearProtocol.PATH_DIAGNOSTICS_REQUEST, requestId,
                WearProtocol.encode(RequestId.serializer(), RequestId(requestId)), REPORT_TIMEOUT_MS)
            val report = reply?.let { WearProtocol.decode(DiagnosticsReply.serializer(), it).report }
            record("DIAGNOSE", if (report != null) "Uhr-Bericht erhalten (${report.length} Zeichen)" else "Kein Uhr-Bericht erhalten")
            if (report != null) lastWatchReport = report
        }
        return buildPhoneReport() + "\n" + (lastWatchReport ?: "INTERCOM UNLOCK | UHR\n(kein Bericht von der Uhr)\n")
    }

    private fun buildPhoneReport(): String {
        val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.GERMANY)
        val dateTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.GERMANY)
        val s = state.value
        val watch = s.watchStatus
        return DiagnosticReport.build(
            title = "Handy",
            header = listOf(
                "App" to "${BuildInfo.versionName(app)} (${BuildInfo.versionCode(app)})",
                "Handy" to "${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE}/${Build.VERSION.SDK_INT}",
                "Erstellt" to dateTime.format(Date()),
            ),
            summary = listOf(
                "Uhr erreichbar" to (s.watchNode ?: "nein"),
                "Uhr-Status" to (watch?.let {
                    "gekoppelt=${it.paired}, '${it.deviceName ?: "-"}', neu einrichten=${it.needsRepairing}, App ${it.appVersion ?: "?"}, " +
                        "Stand ${dateTime.format(Date(it.updatedAt))}"
                } ?: "unbekannt"),
                "Kopplungsschritt" to s.pairingStep.name,
            ),
            events = log.events,
            droppedEvents = log.dropped,
            formatTime = { time.format(Date(it)) },
            secrets = listOfNotNull(password, lastCode, tokens?.accessToken, tokens?.refreshToken),
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Internals
    // ---------------------------------------------------------------------------------------------

    /** Sends [data] to [node] and waits for the reply with the same [id]. */
    private suspend fun request(node: Node, path: String, id: String, data: ByteArray, timeoutMs: Long): ByteArray? {
        val deferred = CompletableDeferred<ByteArray>()
        pending[id] = deferred
        return try {
            messageClient.sendMessage(node.id, path, data).await()
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            pending.remove(id)
        }
    }

    private fun clearSecrets() {
        email = null
        password = null
        lastCode = null
        hardwareId = null
        tokens = null
    }

    private fun run(action: String, block: suspend () -> Unit) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                block()
            } catch (e: RingException) {
                record("FEHLER", "$action: ${e.javaClass.simpleName}: ${e.message}")
                if (e is RingException.InvalidTwoFactorCode) _state.update { it.copy(pairingStep = PairingStep.CODE) }
                setStatus(userMessage(e), error = true)
            } catch (e: Exception) {
                record("FEHLER", "$action: unerwartet ${e.javaClass.name}")
                setStatus("Fehler (${e.javaClass.simpleName}). Bitte Bericht kopieren.", error = true)
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    private fun userMessage(e: RingException): String = when (e) {
        is RingException.Network -> "Keine Verbindung zu Ring. Internet prüfen."
        is RingException.InvalidCredentials -> "E-Mail oder Passwort falsch."
        is RingException.InvalidTwoFactorCode -> "2FA-Code falsch oder abgelaufen."
        is RingException.RateLimited -> e.message ?: "Zu viele Anfragen."
        is RingException.InvalidRefreshToken -> "Anmeldung abgelaufen. Bitte neu koppeln."
        is RingException.Unauthorized -> "Ring hat das Token abgelehnt. Bitte neu koppeln."
        is RingException.UnlockRejected -> "Intercom hat das Öffnen abgelehnt (Code ${e.resultCode})."
        is RingException.Http -> "Unerwartete Antwort von Ring (HTTP ${e.httpStatus})."
        is RingException.InvalidResponse -> e.message ?: "Ungültige Antwort von Ring."
    }

    private fun describe(result: LoginResult.TwoFactorRequired): String = when (result.method) {
        TwoFactorMethod.SMS -> "per SMS an ${result.maskedPhone ?: "dein Telefon"} gesendet"
        TwoFactorMethod.EMAIL -> "per E-Mail gesendet"
        TwoFactorMethod.TOTP -> "aus deiner Authenticator-App"
        null -> "per SMS oder E-Mail gesendet"
    }

    private fun record(category: String, message: String) = PhoneLog.add(category, message)

    private fun setStatus(message: String, error: Boolean = false) {
        _state.update { it.copy(status = message, statusIsError = error) }
    }

    override fun onCleared() {
        messageClient.removeListener(messageListener)
        dataClient.removeListener(dataListener)
        clearSecrets()
    }

    private companion object {
        const val ACK_TIMEOUT_MS = 15_000L
        const val TEST_TIMEOUT_MS = 30_000L
        const val REPORT_TIMEOUT_MS = 20_000L
    }
}
