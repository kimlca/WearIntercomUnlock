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
        deviceModel = "Intercom Unlock (watch)",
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
        record("APP", "Phone ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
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
                "WATCH",
                when {
                    found == null -> "No watch reachable (neither capability nor connected watch)"
                    found.second -> "Watch reachable: ${node!!.displayName} (capability)"
                    else -> "Watch connected: ${node!!.displayName}, but no capability (app missing or Play services not synced yet)"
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
        setStatus(app.getString(R.string.pairing_start_hint))
    }

    fun cancelPairing() {
        record("PAIRING", "Cancelled, tokens discarded")
        clearSecrets()
        _state.update { it.copy(pairingStep = PairingStep.IDLE, intercoms = emptyList(), twoFactor = null) }
        setStatus(app.getString(R.string.pairing_cancelled))
    }

    fun login(email: String, password: String) {
        if (email.isBlank() || password.isEmpty()) {
            setStatus(app.getString(R.string.enter_email_password), error = true)
            return
        }
        this.email = email.trim()
        this.password = password
        // A fresh hardware ID per pairing: Ring binds the tokens to it, and only the watch uses it.
        val id = RingClient.newHardwareId().also { hardwareId = it }
        run("Login") {
            record("PAIRING", "Login started, hardware_id=$id")
            handleLogin(client.login(this.email!!, password, id))
        }
    }

    fun submitCode(code: String) {
        val email = email
        val password = password
        val id = hardwareId
        val trimmed = code.trim()
        if (email == null || password == null || id == null) return startPairing()
        if (trimmed.isEmpty()) return setStatus(app.getString(R.string.enter_2fa_code), error = true)
        lastCode = trimmed
        run("2FA") {
            record("PAIRING", "Login with 2FA code (${trimmed.length} characters)")
            handleLogin(client.login(email, password, id, trimmed))
        }
    }

    fun requestNewCode() {
        val email = email ?: return
        val password = password ?: return
        val id = hardwareId ?: return
        run("New code") {
            record("PAIRING", "New 2FA code requested")
            handleLogin(client.login(email, password, id))
        }
    }

    private suspend fun handleLogin(result: LoginResult) {
        when (result) {
            is LoginResult.TwoFactorRequired -> {
                record("PAIRING", "2FA required: ${result.method ?: "unknown"}")
                _state.update { it.copy(pairingStep = PairingStep.CODE, twoFactor = result) }
                setStatus(app.getString(R.string.enter_code_via, describe(result)))
            }
            is LoginResult.Success -> {
                tokens = result.tokens
                tokensObtainedAt = System.currentTimeMillis()
                // The password is not needed any more.
                password = null
                record("PAIRING", "Login OK, access token valid for ${result.tokens.expiresInSeconds} s")
                // Device list with the access token only, no refresh (the watch owns the refresh token).
                val intercoms = client.listIntercoms(result.tokens.accessToken, hardwareId!!)
                record("PAIRING", "Intercoms: " + intercoms.joinToString { "'${it.name}' id=${it.id} ${it.kind}" }.ifEmpty { "none" })
                _state.update { it.copy(pairingStep = PairingStep.CHOOSE_INTERCOM, intercoms = intercoms, twoFactor = null) }
                setStatus(
                    app.getString(if (intercoms.isEmpty()) R.string.no_intercoms_in_account else R.string.choose_intercom),
                    error = intercoms.isEmpty(),
                )
            }
        }
    }

    fun pairWith(intercom: RingIntercom) {
        val tokens = tokens ?: return startPairing()
        val id = hardwareId ?: return startPairing()
        run("Pairing") {
            val node = findWatch()
            if (node == null) {
                record("PAIRING", "No watch reachable")
                setStatus(app.getString(R.string.no_watch_check_install), error = true)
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
            record("PAIRING", "Sending to '${node.displayName}' (${payload.pairingId.take(8)}), intercom '${intercom.name}'")
            val reply = request(node, WearProtocol.PATH_PAIRING, payload.pairingId,
                WearProtocol.encode(PairingPayload.serializer(), payload), ACK_TIMEOUT_MS)
            val ack = reply?.let { WearProtocol.decode(PairingAck.serializer(), it) }
            when {
                ack == null -> {
                    record("PAIRING", "No acknowledgement from the watch within ${ACK_TIMEOUT_MS / 1000} s")
                    setStatus(app.getString(R.string.no_ack), error = true)
                }
                !ack.success -> {
                    record("PAIRING", "Watch reports error: ${ack.error}")
                    setStatus(app.getString(R.string.watch_reports_error, ack.error ?: app.getString(R.string.error_word)), error = true)
                }
                else -> {
                    record("PAIRING", "Watch acknowledged, tokens deleted on the phone")
                    clearSecrets()
                    _state.update { it.copy(pairingStep = PairingStep.IDLE, intercoms = emptyList()) }
                    setStatus(app.getString(R.string.paired_done, intercom.name))
                    refreshWatch()
                }
            }
        }
    }

    fun unpairWatch() {
        run("Unpair") {
            val node = findWatch() ?: return@run setStatus(app.getString(R.string.no_watch_reachable), error = true)
            val requestId = UUID.randomUUID().toString()
            messageClient.sendMessage(node.id, WearProtocol.PATH_UNPAIR,
                WearProtocol.encode(RequestId.serializer(), RequestId(requestId))).await()
            record("WATCH", "Pairing on the watch removed")
            setStatus(app.getString(R.string.unpaired_done))
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Tests and diagnostics
    // ---------------------------------------------------------------------------------------------

    fun unlockViaWatch() {
        run("Unlock via watch") {
            val node = findWatch() ?: return@run setStatus(app.getString(R.string.no_watch_reachable), error = true)
            val requestId = UUID.randomUUID().toString()
            record("TEST", "Unlock via the watch requested")
            val reply = request(node, WearProtocol.PATH_UNLOCK_TEST, requestId,
                WearProtocol.encode(RequestId.serializer(), RequestId(requestId)), TEST_TIMEOUT_MS)
            val result = reply?.let { WearProtocol.decode(UnlockTestResult.serializer(), it) }
            if (result == null) {
                record("TEST", "No answer from the watch")
                setStatus(app.getString(R.string.no_answer_watch), error = true)
            } else {
                record("TEST", "Watch: ${if (result.success) "OK" else "ERROR"} ${result.message}")
                setStatus(result.message, error = !result.success)
            }
        }
    }

    /** Requests the watch report and returns phone + watch report as one text (null on failure). */
    suspend fun fetchCombinedReport(): String {
        val node = findWatch()
        if (node == null) {
            record("DIAGNOSTICS", "No watch reachable, phone report only")
        } else {
            val requestId = UUID.randomUUID().toString()
            record("DIAGNOSTICS", "Watch report requested")
            val reply = request(node, WearProtocol.PATH_DIAGNOSTICS_REQUEST, requestId,
                WearProtocol.encode(RequestId.serializer(), RequestId(requestId)), REPORT_TIMEOUT_MS)
            val report = reply?.let { WearProtocol.decode(DiagnosticsReply.serializer(), it).report }
            record("DIAGNOSTICS", if (report != null) "Watch report received (${report.length} characters)" else "No watch report received")
            if (report != null) lastWatchReport = report
        }
        return buildPhoneReport() + "\n" + (lastWatchReport ?: "INTERCOM UNLOCK | WATCH\n(no report from the watch)\n")
    }

    private fun buildPhoneReport(): String {
        val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
        val dateTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
        val s = state.value
        val watch = s.watchStatus
        return DiagnosticReport.build(
            title = "Phone",
            header = listOf(
                "App" to "${BuildInfo.versionName(app)} (${BuildInfo.versionCode(app)})",
                "Phone" to "${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE}/${Build.VERSION.SDK_INT}",
                "Created" to dateTime.format(Date()),
            ),
            summary = listOf(
                "Watch reachable" to (s.watchNode ?: "no"),
                "Watch status" to (watch?.let {
                    "paired=${it.paired}, '${it.deviceName ?: "-"}', needs re-pairing=${it.needsRepairing}, app ${it.appVersion ?: "?"}, " +
                        "as of ${dateTime.format(Date(it.updatedAt))}"
                } ?: "unknown"),
                "Pairing step" to s.pairingStep.name,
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
                record("ERROR", "$action: ${e.javaClass.simpleName}: ${e.message}")
                if (e is RingException.InvalidTwoFactorCode) _state.update { it.copy(pairingStep = PairingStep.CODE) }
                setStatus(userMessage(e), error = true)
            } catch (e: Exception) {
                record("ERROR", "$action: unexpected ${e.javaClass.name}")
                setStatus(app.getString(R.string.error_copy_report, e.javaClass.simpleName), error = true)
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    private fun userMessage(e: RingException): String = when (e) {
        is RingException.Network -> app.getString(R.string.err_network)
        is RingException.InvalidCredentials -> app.getString(R.string.err_credentials)
        is RingException.InvalidTwoFactorCode -> app.getString(R.string.err_2fa)
        is RingException.RateLimited -> e.retryAfterSeconds?.let { app.getString(R.string.err_rate_limited_in, it.toInt()) }
            ?: app.getString(R.string.err_rate_limited)
        is RingException.InvalidRefreshToken -> app.getString(R.string.err_refresh_invalid_pair)
        is RingException.Unauthorized -> app.getString(R.string.err_unauthorized_pair)
        is RingException.UnlockRejected -> app.getString(R.string.err_unlock_rejected, e.resultCode)
        is RingException.Http -> app.getString(R.string.err_http, e.httpStatus)
        is RingException.InvalidResponse -> app.getString(R.string.err_invalid_response)
    }

    private fun describe(result: LoginResult.TwoFactorRequired): String = when (result.method) {
        TwoFactorMethod.SMS -> app.getString(R.string.via_sms, result.maskedPhone ?: app.getString(R.string.your_phone))
        TwoFactorMethod.EMAIL -> app.getString(R.string.via_email)
        TwoFactorMethod.TOTP -> app.getString(R.string.via_totp)
        null -> app.getString(R.string.via_unknown)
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
