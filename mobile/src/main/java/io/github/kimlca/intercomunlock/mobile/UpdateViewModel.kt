package io.github.kimlca.intercomunlock.mobile

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.IntentCompat
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.net.toUri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Wearable
import io.github.kimlca.intercomunlock.update.AppVersion
import io.github.kimlca.intercomunlock.update.ReleaseCatalog
import io.github.kimlca.intercomunlock.wear.RequestId
import io.github.kimlca.intercomunlock.wear.UpdateProgress
import io.github.kimlca.intercomunlock.wear.UpdateStage
import io.github.kimlca.intercomunlock.wear.WearProtocol
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.io.File
import java.util.UUID

/**
 * In-app updates from the public GitHub releases (pre-releases included):
 * - the phone app updates itself (Android shows its install dialog),
 * - the watch app is updated by sending `/update/request` to the watch, which downloads and
 *   installs its own APK and reports [UpdateProgress] back.
 */
class UpdateViewModel(application: Application) : AndroidViewModel(application) {

    data class UiState(
        val busy: Boolean = false,
        val status: String? = null,
        val statusIsError: Boolean = false,
        /** 0..100 while downloading, null otherwise. */
        val progress: Int? = null,
    )

    private val app = application
    private val catalog = ReleaseCatalog()
    private val messageClient = Wearable.getMessageClient(application)

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    /** Request ID of the running watch update; progress messages with other IDs are ignored. */
    private var watchRequestId: String? = null
    private var watchTimeout: Job? = null

    private val progressListener = MessageClient.OnMessageReceivedListener { event ->
        if (event.path != WearProtocol.PATH_UPDATE_PROGRESS) return@OnMessageReceivedListener
        val progress = runCatching { WearProtocol.decode(UpdateProgress.serializer(), event.data) }.getOrNull()
            ?: return@OnMessageReceivedListener
        // DONE also arrives from the new watch version after a confirmation, possibly later.
        if (progress.requestId == watchRequestId || progress.stage == UpdateStage.DONE) onWatchProgress(progress)
    }

    init {
        messageClient.addListener(progressListener)
    }

    // ---------------------------------------------------------------------------------------------
    // Phone
    // ---------------------------------------------------------------------------------------------

    fun updatePhone() {
        if (state.value.busy) return
        setStatus(app.getString(R.string.update_searching), busy = true)
        viewModelScope.launch {
            val apk = File(app.cacheDir, "phone-update.apk")
            try {
                val installed = BuildInfo.versionName(app)
                PhoneLog.add("UPDATE", "Phone: checking releases, installed ${BuildInfo.versionLabel(app)}")
                val asset = catalog.newestAsset("phone")
                if (asset == null) {
                    PhoneLog.add("UPDATE", "Phone: no APK in the releases")
                    return@launch setStatus(app.getString(R.string.update_no_release), error = true)
                }
                if (AppVersion.isNewer(asset.tag, installed) != true) {
                    PhoneLog.add("UPDATE", "Phone: up to date (newest release ${asset.tag})")
                    return@launch setStatus(app.getString(R.string.update_phone_up_to_date, installed))
                }
                if (!app.packageManager.canRequestPackageInstalls()) {
                    PhoneLog.add("UPDATE", "Phone: install unknown apps not allowed yet, opening settings")
                    setStatus(app.getString(R.string.update_allow_installs), error = true)
                    app.startActivity(
                        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${app.packageName}".toUri())
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                    return@launch
                }
                val version = asset.tag.removePrefix("v")
                catalog.download(asset, apk) { progress ->
                    _state.update {
                        it.copy(status = app.getString(R.string.update_downloading, version), progress = progress.percent ?: 0)
                    }
                }
                val archive = app.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
                when {
                    archive == null -> throw IllegalStateException("Downloaded APK is invalid")
                    archive.packageName != app.packageName -> throw IllegalStateException("Release APK is not this app")
                    PackageInfoCompat.getLongVersionCode(archive) <= BuildInfo.versionCode(app) ->
                        return@launch setStatus(app.getString(R.string.update_phone_up_to_date, installed))
                }
                PhoneLog.add("UPDATE", "Phone: downloaded ${asset.name}, installing")
                install(apk)
                setStatus(app.getString(R.string.update_confirm_on_phone, version))
            } catch (e: Exception) {
                PhoneLog.add("UPDATE", "Phone: failed: ${e.javaClass.simpleName}: ${e.message}")
                setStatus(app.getString(R.string.update_failed, e.message ?: e.javaClass.simpleName), error = true)
            } finally {
                apk.delete()
                _state.update { it.copy(busy = false, progress = null) }
            }
        }
    }

    private fun install(apk: File) {
        val installer = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setSize(apk.length())
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            apk.inputStream().use { input ->
                session.openWrite("base.apk", 0, apk.length()).use { output ->
                    input.copyTo(output)
                    session.fsync(output)
                }
            }
            val callback = PendingIntent.getBroadcast(
                app, sessionId, Intent(app, PhoneUpdateReceiver::class.java),
                // The installer fills in the status extras, so the intent must be mutable.
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            session.commit(callback.intentSender)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Watch
    // ---------------------------------------------------------------------------------------------

    fun updateWatch() {
        if (state.value.busy) return
        setStatus(app.getString(R.string.update_watch_contacting), busy = true)
        viewModelScope.launch {
            val node = WatchConnection.find(app)?.first
            if (node == null) {
                PhoneLog.add("UPDATE", "Watch: no watch reachable")
                return@launch setStatus(app.getString(R.string.no_watch_reachable), error = true)
            }
            val requestId = UUID.randomUUID().toString()
            watchRequestId = requestId
            PhoneLog.add("UPDATE", "Watch: update requested (${requestId.take(8)})")
            val sent = runCatching {
                messageClient.sendMessage(
                    node.id, WearProtocol.PATH_UPDATE_REQUEST, WearProtocol.encode(RequestId.serializer(), RequestId(requestId)),
                ).await()
            }.isSuccess
            if (!sent) {
                PhoneLog.add("UPDATE", "Watch: request not sent")
                return@launch setStatus(app.getString(R.string.no_answer_watch), error = true)
            }
            restartWatchTimeout()
        }
    }

    private fun onWatchProgress(progress: UpdateProgress) {
        PhoneLog.add("UPDATE", "Watch: ${progress.stage}" + listOfNotNull(progress.version, progress.percent?.let { "$it %" }, progress.detail)
            .joinToString(prefix = " ").trimEnd())
        val version = progress.version.orEmpty()
        val (text, error, finished) = when (progress.stage) {
            UpdateStage.CHECKING -> Triple(app.getString(R.string.update_watch_checking), false, false)
            UpdateStage.UP_TO_DATE -> Triple(app.getString(R.string.update_watch_up_to_date, version), false, true)
            UpdateStage.DOWNLOADING -> Triple(app.getString(R.string.update_watch_downloading, version), false, false)
            UpdateStage.INSTALLING -> Triple(app.getString(R.string.update_watch_installing, version), false, false)
            UpdateStage.CONFIRM_ON_WATCH -> Triple(app.getString(R.string.update_watch_confirm), false, true)
            UpdateStage.INSTALLS_NOT_ALLOWED, UpdateStage.NOTIFICATIONS_NOT_ALLOWED ->
                Triple(app.getString(R.string.update_watch_permission_missing), true, true)
            UpdateStage.DONE -> Triple(app.getString(R.string.update_watch_done, version), false, true)
            else -> Triple(app.getString(R.string.update_failed, progress.detail ?: progress.stage), true, true)
        }
        _state.update {
            it.copy(
                status = text,
                statusIsError = error,
                progress = if (progress.stage == UpdateStage.DOWNLOADING) progress.percent ?: 0 else null,
                busy = !finished,
            )
        }
        if (finished) {
            watchTimeout?.cancel()
            if (progress.stage != UpdateStage.CONFIRM_ON_WATCH) watchRequestId = null
        } else {
            restartWatchTimeout(firstAnswer = false)
        }
    }

    /**
     * Gives up waiting if the watch sends nothing for a while. The first answer (CHECKING)
     * comes within a second; if it does not, the watch app is probably older than the
     * updater and does not know `/update/request`.
     */
    private fun restartWatchTimeout(firstAnswer: Boolean = true) {
        watchTimeout?.cancel()
        val timeout = if (firstAnswer) WATCH_FIRST_ANSWER_TIMEOUT_MS else WATCH_SILENCE_TIMEOUT_MS
        watchTimeout = viewModelScope.launch {
            delay(timeout)
            PhoneLog.add("UPDATE", if (firstAnswer) "Watch: no answer within ${timeout / 1000} s" else "Watch: no progress for ${timeout / 1000} s")
            watchRequestId = null
            setStatus(app.getString(if (firstAnswer) R.string.update_watch_no_answer else R.string.no_answer_watch), error = true)
        }
    }

    private fun setStatus(message: String, error: Boolean = false, busy: Boolean = false) {
        _state.update { it.copy(status = message, statusIsError = error, busy = busy, progress = null) }
    }

    override fun onCleared() {
        messageClient.removeListener(progressListener)
    }

    private companion object {
        const val WATCH_FIRST_ANSWER_TIMEOUT_MS = 20_000L
        const val WATCH_SILENCE_TIMEOUT_MS = 120_000L
    }
}

/** Result of the phone's self-update install session (from [UpdateViewModel]). */
class PhoneUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // The app is in the foreground (the user just tapped the button), so the
                // confirmation dialog may be shown.
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)?.let {
                    context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
            PackageInstaller.STATUS_SUCCESS -> Unit // the app is replaced and restarted
            else -> {
                val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                PhoneLog.add("UPDATE", "Phone: install failed (status $status): ${message.take(160)}")
                Toast.makeText(context, context.getString(R.string.update_failed, message.ifEmpty { "status $status" }), Toast.LENGTH_LONG).show()
            }
        }
    }
}
