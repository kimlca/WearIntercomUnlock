package io.github.kimlca.intercomunlock.mobile

import android.app.Application
import android.content.Context
import android.os.Build
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.kimlca.intercomunlock.diagnostics.DiagnosticLog
import io.github.kimlca.intercomunlock.diagnostics.DiagnosticReport
import io.github.kimlca.intercomunlock.ring.LoginResult
import io.github.kimlca.intercomunlock.ring.RingClient
import io.github.kimlca.intercomunlock.ring.RingException
import io.github.kimlca.intercomunlock.ring.RingIntercom
import io.github.kimlca.intercomunlock.ring.RingTokens
import io.github.kimlca.intercomunlock.ring.TwoFactorMethod
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Ring test screen: login incl. 2FA, intercom list, refresh test, unlock test, diagnostic report.
 *
 * Tokens, password and 2FA code live only in this ViewModel's memory and are dropped on
 * [discard] and when the ViewModel is cleared. Nothing token-related is persisted. The only
 * stored value is the test hardware ID, so repeated tests reuse one entry in Ring's
 * "Authorized Client Devices" list.
 */
class RingTestViewModel(application: Application) : AndroidViewModel(application) {

    enum class Phase { LOGGED_OUT, AWAITING_CODE, LOGGED_IN }

    data class UiState(
        val phase: Phase = Phase.LOGGED_OUT,
        val busy: Boolean = false,
        val twoFactor: LoginResult.TwoFactorRequired? = null,
        val intercoms: List<RingIntercom> = emptyList(),
        /** Last result, shown prominently. */
        val status: String? = null,
        val statusIsError: Boolean = false,
        /** An unlock was sent; ask the user whether the door actually opened. */
        val awaitingObservation: Boolean = false,
        val events: List<DiagnosticLog.Event> = emptyList(),
    )

    private val log = DiagnosticLog()
    private val prefs = application.getSharedPreferences("diagnostics", Context.MODE_PRIVATE)
    val hardwareId: String = prefs.getString(KEY_HARDWARE_ID, null)
        ?: RingClient.newHardwareId().also { prefs.edit { putString(KEY_HARDWARE_ID, it) } }

    private val client = RingClient(
        deviceModel = "Intercom Unlock (Handy-Test)",
        onSessionCreated = { record("SESSION", "Ring hat eine Session verlangt, angelegt") },
        onExchange = { exchange ->
            log.add(exchange)
            publishEvents()
        },
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    // In-memory secrets. Also used to redact the report.
    private var email: String? = null
    private var password: String? = null
    private var lastCode: String? = null
    private var tokens: RingTokens? = null
    private val previousTokens = mutableListOf<String>()

    // Summary for the report.
    private val summary = linkedMapOf<String, String>()

    init {
        record("APP", "Ring-Test geöffnet, hardware_id=$hardwareId")
    }

    // ---------------------------------------------------------------------------------------------
    // Actions
    // ---------------------------------------------------------------------------------------------

    fun login(email: String, password: String) {
        if (email.isBlank() || password.isEmpty()) {
            setStatus("Bitte E-Mail und Passwort eingeben.", error = true)
            return
        }
        this.email = email.trim()
        this.password = password
        this.lastCode = null
        run("Anmeldung") {
            record("LOGIN", "Passwort-Login gestartet")
            handleLogin(client.login(this.email!!, password, hardwareId))
        }
    }

    fun submitCode(code: String) {
        val email = email
        val password = password
        if (email == null || password == null) {
            setStatus("Bitte zuerst neu anmelden.", error = true)
            _state.update { it.copy(phase = Phase.LOGGED_OUT) }
            return
        }
        val trimmed = code.trim()
        if (trimmed.isEmpty()) {
            setStatus("Bitte den 2FA-Code eingeben.", error = true)
            return
        }
        lastCode = trimmed
        run("2FA") {
            record("LOGIN", "Login mit 2FA-Code (${trimmed.length} Zeichen)")
            handleLogin(client.login(email, password, hardwareId, trimmed))
        }
    }

    fun requestNewCode() {
        val email = email
        val password = password ?: return
        run("Neuer Code") {
            record("LOGIN", "Neuer 2FA-Code angefordert")
            handleLogin(client.login(email!!, password, hardwareId))
        }
    }

    fun reloadIntercoms() {
        val current = tokens ?: return
        run("Geräteliste") { loadIntercoms(current) }
    }

    fun refreshTest() {
        val current = tokens ?: return
        run("Refresh") {
            record("REFRESH", "Token-Refresh gestartet")
            val renewed = client.refresh(current.refreshToken, hardwareId)
            replaceTokens(renewed)
            val rotated = renewed.refreshToken != current.refreshToken
            record("REFRESH", "OK, Refresh-Token rotiert=$rotated, Access-Token gültig ${renewed.expiresInSeconds} s")
            summary["Refresh"] = "OK, rotiert=$rotated, expires_in=${renewed.expiresInSeconds} s"
            setStatus("Refresh ok. Refresh-Token rotiert: ${if (rotated) "ja" else "nein"}.")
        }
    }

    fun unlockTest(intercom: RingIntercom) {
        if (tokens == null) return
        run("Öffnen") {
            record("UNLOCK", "Öffnen von '${intercom.name}' (id=${intercom.id}) gestartet")
            val resultCode = try {
                client.unlock(tokens!!.accessToken, hardwareId, intercom.id)
            } catch (e: RingException.Unauthorized) {
                // Same rule as on the watch: refresh once and retry.
                record("UNLOCK", "401, refreshe einmal und versuche erneut")
                replaceTokens(client.refresh(tokens!!.refreshToken, hardwareId))
                client.unlock(tokens!!.accessToken, hardwareId, intercom.id)
            }
            val codeText = resultCode?.toString() ?: "nicht vorhanden"
            record("UNLOCK", "OK, result.code=$codeText")
            summary["Öffnen"] = "OK, result.code=$codeText (${intercom.kind})"
            _state.update { it.copy(awaitingObservation = true) }
            setStatus("Tür-Öffnen gesendet.")
        }
    }

    fun recordObservation(opened: Boolean) {
        val text = if (opened) "Tür hat sich geöffnet" else "Tür hat sich NICHT geöffnet"
        record("NUTZER", text)
        summary["Beobachtung"] = text
        _state.update { it.copy(awaitingObservation = false) }
        setStatus("Notiert: $text.")
    }

    fun skipObservation() {
        _state.update { it.copy(awaitingObservation = false) }
    }

    /** Drops tokens and credentials. The event log stays until the app is closed. */
    fun discard() {
        record("APP", "Tokens und Zugangsdaten verworfen")
        clearSecrets()
        _state.update { it.copy(phase = Phase.LOGGED_OUT, twoFactor = null, intercoms = emptyList()) }
        setStatus("Tokens verworfen.")
    }

    fun buildReport(): String {
        val versionName = runCatching {
            getApplication<Application>().packageManager
                .getPackageInfo(getApplication<Application>().packageName, 0).versionName
        }.getOrNull() ?: "?"
        val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.GERMANY)
        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.GERMANY)
        return DiagnosticReport.build(
            title = "Ring-Test",
            header = listOf(
                "App" to "$versionName (${BuildInfo.versionCode(getApplication())})",
                "Handy" to "${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE}/${Build.VERSION.SDK_INT}",
                "Erstellt" to dateFormat.format(Date()),
                "hardware_id" to hardwareId,
                "Status" to state.value.phase.name,
            ),
            summary = summary.toList(),
            events = log.events,
            droppedEvents = log.dropped,
            formatTime = { timeFormat.format(Date(it)) },
            secrets = listOfNotNull(password, lastCode, tokens?.accessToken, tokens?.refreshToken) + previousTokens,
        )
    }

    override fun onCleared() {
        clearSecrets()
    }

    // ---------------------------------------------------------------------------------------------
    // Internals
    // ---------------------------------------------------------------------------------------------

    private suspend fun handleLogin(result: LoginResult) {
        when (result) {
            is LoginResult.TwoFactorRequired -> {
                val via = describe(result)
                record("LOGIN", "2FA erforderlich: ${result.method ?: "unbekannt"}")
                summary["2FA"] = result.method?.name ?: "unbekannt"
                _state.update { it.copy(phase = Phase.AWAITING_CODE, twoFactor = result) }
                setStatus("Code eingeben: $via")
            }
            is LoginResult.Success -> {
                replaceTokens(result.tokens)
                record("LOGIN", "OK, Access-Token gültig ${result.tokens.expiresInSeconds} s")
                summary["Login"] = "OK, expires_in=${result.tokens.expiresInSeconds} s"
                _state.update { it.copy(phase = Phase.LOGGED_IN, twoFactor = null) }
                loadIntercoms(result.tokens)
            }
        }
    }

    private suspend fun loadIntercoms(current: RingTokens) {
        val intercoms = client.listIntercoms(current.accessToken, hardwareId)
        record(
            "GERÄTE",
            if (intercoms.isEmpty()) "Keine Intercoms gefunden"
            else intercoms.joinToString { "'${it.name}' id=${it.id} ${it.kind}" },
        )
        summary["Intercoms"] = if (intercoms.isEmpty()) "keine" else intercoms.joinToString { it.kind }
        _state.update { it.copy(intercoms = intercoms) }
        setStatus(
            if (intercoms.isEmpty()) "Angemeldet, aber keine Intercoms im Account gefunden."
            else "Angemeldet. ${intercoms.size} Intercom(s) gefunden.",
            error = intercoms.isEmpty(),
        )
    }

    private fun replaceTokens(new: RingTokens) {
        tokens?.let { previousTokens += listOf(it.accessToken, it.refreshToken) }
        tokens = new
    }

    private fun clearSecrets() {
        email = null
        password = null
        lastCode = null
        tokens = null
        previousTokens.clear()
    }

    /** Runs [block] once at a time, mapping errors to a status message and a log entry. */
    private fun run(action: String, block: suspend () -> Unit) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                block()
            } catch (e: RingException) {
                record("FEHLER", "$action: ${e.javaClass.simpleName}: ${e.message}")
                summary[action] = "FEHLER ${e.javaClass.simpleName}"
                if (e is RingException.InvalidTwoFactorCode) {
                    _state.update { it.copy(phase = Phase.AWAITING_CODE) }
                }
                setStatus(userMessage(e), error = true)
            } catch (e: Exception) {
                // Unexpected: class name only, messages of foreign exceptions are not trusted.
                record("FEHLER", "$action: unerwartet ${e.javaClass.name}")
                summary[action] = "FEHLER ${e.javaClass.simpleName}"
                setStatus("Unerwarteter Fehler (${e.javaClass.simpleName}). Bitte Bericht kopieren.", error = true)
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
        is RingException.InvalidRefreshToken -> "Refresh-Token ungültig. Bitte neu anmelden."
        is RingException.Unauthorized -> "Ring hat das Token abgelehnt."
        is RingException.UnlockRejected -> "Intercom hat das Öffnen abgelehnt (Code ${e.resultCode}). Steht es auf „Direct Unlock“?"
        is RingException.Http -> "Unerwartete Antwort von Ring (HTTP ${e.httpStatus})."
        is RingException.InvalidResponse -> e.message ?: "Ungültige Antwort von Ring."
    }

    private fun describe(result: LoginResult.TwoFactorRequired): String = when (result.method) {
        TwoFactorMethod.SMS -> "per SMS an ${result.maskedPhone ?: "dein Telefon"} gesendet"
        TwoFactorMethod.EMAIL -> "per E-Mail gesendet"
        TwoFactorMethod.TOTP -> "aus deiner Authenticator-App"
        null -> "per SMS oder E-Mail gesendet"
    }

    private fun record(category: String, message: String) {
        log.add(category, message)
        publishEvents()
    }

    private fun publishEvents() {
        _state.update { it.copy(events = log.events) }
    }

    private fun setStatus(message: String, error: Boolean = false) {
        _state.update { it.copy(status = message, statusIsError = error) }
    }

    private companion object {
        const val KEY_HARDWARE_ID = "test_hardware_id"
    }
}
