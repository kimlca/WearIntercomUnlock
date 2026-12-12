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

    private val app = application
    private val log = DiagnosticLog()
    private val prefs = application.getSharedPreferences("diagnostics", Context.MODE_PRIVATE)
    val hardwareId: String = prefs.getString(KEY_HARDWARE_ID, null)
        ?: RingClient.newHardwareId().also { prefs.edit { putString(KEY_HARDWARE_ID, it) } }

    private val client = RingClient(
        deviceModel = "Intercom Unlock (phone test)",
        onSessionCreated = { record("SESSION", "Ring required a session, created") },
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
        record("APP", "Ring test opened, hardware_id=$hardwareId")
    }

    // ---------------------------------------------------------------------------------------------
    // Actions
    // ---------------------------------------------------------------------------------------------

    fun login(email: String, password: String) {
        if (email.isBlank() || password.isEmpty()) {
            setStatus(app.getString(R.string.enter_email_password), error = true)
            return
        }
        this.email = email.trim()
        this.password = password
        this.lastCode = null
        run("Login") {
            record("LOGIN", "Password login started")
            handleLogin(client.login(this.email!!, password, hardwareId))
        }
    }

    fun submitCode(code: String) {
        val email = email
        val password = password
        if (email == null || password == null) {
            setStatus(app.getString(R.string.login_again_first), error = true)
            _state.update { it.copy(phase = Phase.LOGGED_OUT) }
            return
        }
        val trimmed = code.trim()
        if (trimmed.isEmpty()) {
            setStatus(app.getString(R.string.enter_2fa_code), error = true)
            return
        }
        lastCode = trimmed
        run("2FA") {
            record("LOGIN", "Login with 2FA code (${trimmed.length} characters)")
            handleLogin(client.login(email, password, hardwareId, trimmed))
        }
    }

    fun requestNewCode() {
        val email = email
        val password = password ?: return
        run("New code") {
            record("LOGIN", "New 2FA code requested")
            handleLogin(client.login(email!!, password, hardwareId))
        }
    }

    fun reloadIntercoms() {
        val current = tokens ?: return
        run("Device list") { loadIntercoms(current) }
    }

    fun refreshTest() {
        val current = tokens ?: return
        run("Refresh") {
            record("REFRESH", "Token refresh started")
            val renewed = client.refresh(current.refreshToken, hardwareId)
            replaceTokens(renewed)
            val rotated = renewed.refreshToken != current.refreshToken
            record("REFRESH", "OK, refresh token rotated=$rotated, access token valid for ${renewed.expiresInSeconds} s")
            summary["Refresh"] = "OK, rotated=$rotated, expires_in=${renewed.expiresInSeconds} s"
            setStatus(app.getString(R.string.refresh_ok_rotated, app.getString(if (rotated) R.string.yes else R.string.no)))
        }
    }

    fun unlockTest(intercom: RingIntercom) {
        if (tokens == null) return
        run("Unlock") {
            record("UNLOCK", "Unlock of '${intercom.name}' (id=${intercom.id}) started")
            val resultCode = try {
                client.unlock(tokens!!.accessToken, hardwareId, intercom.id)
            } catch (e: RingException.Unauthorized) {
                // Same rule as on the watch: refresh once and retry.
                record("UNLOCK", "401, refreshing once and retrying")
                replaceTokens(client.refresh(tokens!!.refreshToken, hardwareId))
                client.unlock(tokens!!.accessToken, hardwareId, intercom.id)
            }
            val codeText = resultCode?.toString() ?: "none"
            record("UNLOCK", "OK, result.code=$codeText")
            summary["Unlock"] = "OK, result.code=$codeText (${intercom.kind})"
            _state.update { it.copy(awaitingObservation = true) }
            setStatus(app.getString(R.string.unlock_sent))
        }
    }

    fun recordObservation(opened: Boolean) {
        val text = if (opened) "door opened" else "door did NOT open"
        record("USER", text)
        summary["Observation"] = text
        _state.update { it.copy(awaitingObservation = false) }
        setStatus(app.getString(R.string.noted, app.getString(if (opened) R.string.door_opened else R.string.door_not_opened)))
    }

    fun skipObservation() {
        _state.update { it.copy(awaitingObservation = false) }
    }

    /** Drops tokens and credentials. The event log stays until the app is closed. */
    fun discard() {
        record("APP", "Tokens and credentials discarded")
        clearSecrets()
        _state.update { it.copy(phase = Phase.LOGGED_OUT, twoFactor = null, intercoms = emptyList()) }
        setStatus(app.getString(R.string.tokens_discarded))
    }

    fun buildReport(): String {
        val versionName = runCatching {
            getApplication<Application>().packageManager
                .getPackageInfo(getApplication<Application>().packageName, 0).versionName
        }.getOrNull() ?: "?"
        val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
        return DiagnosticReport.build(
            title = "Ring test",
            header = listOf(
                "App" to "$versionName (${BuildInfo.versionCode(getApplication())})",
                "Phone" to "${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE}/${Build.VERSION.SDK_INT}",
                "Created" to dateFormat.format(Date()),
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
                record("LOGIN", "2FA required: ${result.method ?: "unknown"}")
                summary["2FA"] = result.method?.name ?: "unknown"
                _state.update { it.copy(phase = Phase.AWAITING_CODE, twoFactor = result) }
                setStatus(app.getString(R.string.enter_code_via, via))
            }
            is LoginResult.Success -> {
                replaceTokens(result.tokens)
                record("LOGIN", "OK, access token valid for ${result.tokens.expiresInSeconds} s")
                summary["Login"] = "OK, expires_in=${result.tokens.expiresInSeconds} s"
                _state.update { it.copy(phase = Phase.LOGGED_IN, twoFactor = null) }
                loadIntercoms(result.tokens)
            }
        }
    }

    private suspend fun loadIntercoms(current: RingTokens) {
        val intercoms = client.listIntercoms(current.accessToken, hardwareId)
        record(
            "DEVICES",
            if (intercoms.isEmpty()) "No intercoms found"
            else intercoms.joinToString { "'${it.name}' id=${it.id} ${it.kind}" },
        )
        summary["Intercoms"] = if (intercoms.isEmpty()) "none" else intercoms.joinToString { it.kind }
        _state.update { it.copy(intercoms = intercoms) }
        setStatus(
            if (intercoms.isEmpty()) app.getString(R.string.logged_in_no_intercoms)
            else app.getString(R.string.logged_in_intercoms, intercoms.size),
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
                record("ERROR", "$action: ${e.javaClass.simpleName}: ${e.message}")
                summary[action] = "ERROR ${e.javaClass.simpleName}"
                if (e is RingException.InvalidTwoFactorCode) {
                    _state.update { it.copy(phase = Phase.AWAITING_CODE) }
                }
                setStatus(userMessage(e), error = true)
            } catch (e: Exception) {
                // Unexpected: class name only, messages of foreign exceptions are not trusted.
                record("ERROR", "$action: unexpected ${e.javaClass.name}")
                summary[action] = "ERROR ${e.javaClass.simpleName}"
                setStatus(app.getString(R.string.unexpected_error, e.javaClass.simpleName), error = true)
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
        is RingException.InvalidRefreshToken -> app.getString(R.string.err_refresh_invalid_test)
        is RingException.Unauthorized -> app.getString(R.string.err_unauthorized)
        is RingException.UnlockRejected -> app.getString(R.string.err_unlock_rejected_test, e.resultCode)
        is RingException.Http -> app.getString(R.string.err_http, e.httpStatus)
        is RingException.InvalidResponse -> app.getString(R.string.err_invalid_response)
    }

    private fun describe(result: LoginResult.TwoFactorRequired): String = when (result.method) {
        TwoFactorMethod.SMS -> app.getString(R.string.via_sms, result.maskedPhone ?: app.getString(R.string.your_phone))
        TwoFactorMethod.EMAIL -> app.getString(R.string.via_email)
        TwoFactorMethod.TOTP -> app.getString(R.string.via_totp)
        null -> app.getString(R.string.via_unknown)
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
