package io.github.kimlca.intercomunlock.wear

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import com.google.android.gms.wearable.Wearable
import io.github.kimlca.intercomunlock.update.AppVersion
import io.github.kimlca.intercomunlock.update.ReleaseCatalog
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Self-update of the watch app, started by the phone (`/update/request`). Downloads the newest
 * `watch-x.y.z.apk` from the GitHub releases (pre-releases included) and installs it.
 *
 * Android does not let a background app show the install confirmation. So the update first asks
 * for no user action (allowed for an app updating itself on Android 12+, at least once it was
 * the installer of record); if Android still wants a confirmation, the watch posts a
 * notification "tap to install". Both need two permissions the phone grants over ADB:
 * "install unknown apps" and notifications.
 *
 * Progress goes back to the phone as [UpdateProgress] messages. The app process is replaced
 * by the update, so the final DONE is sent by the new version on start ([reportPendingResult]).
 */
class WatchUpdater(private val context: Context, private val graph: WatchGraph) {
    private val catalog = ReleaseCatalog()
    private val prefs = context.getSharedPreferences("update", Context.MODE_PRIVATE)
    private val running = AtomicBoolean(false)

    // commit(), not apply(): the update replaces this process right after.
    suspend fun update(nodeId: String, requestId: String) {
        if (!running.compareAndSet(false, true)) {
            graph.diagnostics.add("UPDATE", "Update requested while one is running, ignored")
            return
        }
        try {
            runUpdate(nodeId, requestId)
        } finally {
            running.set(false)
        }
    }

    @SuppressLint("ApplySharedPref")
    private suspend fun runUpdate(nodeId: String, requestId: String) {
        val reply: suspend (String, String?, Int?, String?) -> Unit = { stage, version, percent, detail ->
            send(nodeId, UpdateProgress(requestId, stage, version, percent, detail))
        }
        val installed = installedVersion()
        graph.diagnostics.add("UPDATE", "Update requested by the phone, installed ${installed.first} (${installed.second})")
        reply(UpdateStage.CHECKING, installed.first, null, null)
        val apk = File(context.cacheDir, "watch-update.apk")
        try {
            val asset = catalog.newestAsset("watch")
            if (asset == null) {
                graph.diagnostics.add("UPDATE", "No watch APK in the releases")
                return reply(UpdateStage.FAILED, null, null, "No watch APK in the releases")
            }
            if (AppVersion.isNewer(asset.tag, installed.first) != true) {
                graph.diagnostics.add("UPDATE", "Up to date (${installed.first}, newest release ${asset.tag})")
                return reply(UpdateStage.UP_TO_DATE, installed.first, null, null)
            }
            val version = asset.tag.removePrefix("v")
            if (!context.packageManager.canRequestPackageInstalls()) {
                graph.diagnostics.add("UPDATE", "Install unknown apps not allowed for this app")
                return reply(UpdateStage.INSTALLS_NOT_ALLOWED, version, null, null)
            }

            var lastStep = -1
            catalog.download(asset, apk) { progress ->
                val step = (progress.percent ?: 0) / 20 // report every 20 %
                if (step != lastStep) {
                    lastStep = step
                    graph.appScope.launch { reply(UpdateStage.DOWNLOADING, version, progress.percent, null) }
                }
            }
            val archive = context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
            when {
                archive == null -> throw IllegalStateException("Downloaded APK is invalid")
                archive.packageName != context.packageName -> throw IllegalStateException("Release APK is not this app")
                archive.longVersionCode <= installed.second -> {
                    graph.diagnostics.add("UPDATE", "Release ${asset.tag} has no higher versionCode, nothing to do")
                    return reply(UpdateStage.UP_TO_DATE, installed.first, null, null)
                }
            }

            // Remember whom to tell once the new version runs (this process will be replaced).
            prefs.edit()
                .putString(KEY_NODE, nodeId)
                .putString(KEY_REQUEST, requestId)
                .putLong(KEY_TARGET_CODE, archive.longVersionCode)
                .putString(KEY_TARGET_NAME, version)
                .commit()
            graph.diagnostics.add("UPDATE", "Downloaded ${asset.name}, installing")
            reply(UpdateStage.INSTALLING, version, null, null)
            install(apk)
        } catch (e: Exception) {
            graph.diagnostics.add("UPDATE", "Update failed: ${e.javaClass.simpleName}: ${e.message}")
            reply(UpdateStage.FAILED, null, null, "${e.javaClass.simpleName}: ${e.message}")
        } finally {
            apk.delete()
        }
    }

    private fun install(apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setSize(apk.length())
            // Self-update without a dialog where Android allows it; otherwise PENDING_USER_ACTION.
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            apk.inputStream().use { input ->
                session.openWrite("base.apk", 0, apk.length()).use { output ->
                    input.copyTo(output)
                    session.fsync(output)
                }
            }
            val callback = PendingIntent.getBroadcast(
                context, sessionId, Intent(context, UpdateInstallReceiver::class.java),
                // The installer fills in the status extras, so the intent must be mutable.
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            session.commit(callback.intentSender)
        }
    }

    /** Called on app start: if an update was pending and this is the new version, tell the phone. */
    fun reportPendingResult() {
        val node = prefs.getString(KEY_NODE, null) ?: return
        val request = prefs.getString(KEY_REQUEST, null) ?: return
        val target = prefs.getLong(KEY_TARGET_CODE, 0)
        val installed = installedVersion()
        if (installed.second < target) return // still the old version (install pending or failed)
        clearPending()
        graph.diagnostics.add("UPDATE", "Now running ${installed.first} (${installed.second}), update done")
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        graph.appScope.launch { send(node, UpdateProgress(request, UpdateStage.DONE, installed.first)) }
    }

    /** Result of the install session (from [UpdateInstallReceiver]). */
    internal suspend fun onInstallStatus(status: Int, confirm: Intent?, message: String?) {
        val node = prefs.getString(KEY_NODE, null)
        val request = prefs.getString(KEY_REQUEST, null)
        val version = prefs.getString(KEY_TARGET_NAME, null)
        suspend fun reply(stage: String, detail: String? = null) {
            if (node != null && request != null) send(node, UpdateProgress(request, stage, version, null, detail))
        }
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                graph.diagnostics.add("UPDATE", "Android asks for confirmation")
                if (confirm != null && showConfirmNotification(confirm, version)) {
                    reply(UpdateStage.CONFIRM_ON_WATCH)
                } else {
                    graph.diagnostics.add("UPDATE", "Notifications not allowed, cannot ask for confirmation")
                    reply(UpdateStage.NOTIFICATIONS_NOT_ALLOWED)
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                // Usually the process is replaced first and reportPendingResult() reports DONE.
                graph.diagnostics.add("UPDATE", "Install session reports success")
            }
            else -> {
                graph.diagnostics.add("UPDATE", "Install failed (status $status): ${message.orEmpty().take(160)}")
                clearPending()
                reply(UpdateStage.FAILED, "Install failed (status $status): ${message.orEmpty().take(160)}")
            }
        }
    }

    private fun showConfirmNotification(confirm: Intent, version: String?): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return false
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.update_channel), NotificationManager.IMPORTANCE_HIGH),
        )
        val tap = PendingIntent.getActivity(
            context, 0, confirm,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = android.app.Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(context.getString(R.string.update_ready, version ?: ""))
            .setContentText(context.getString(R.string.update_tap_to_install))
            .setContentIntent(tap)
            .setAutoCancel(true)
            .build()
        return runCatching { manager.notify(NOTIFICATION_ID, notification) }.isSuccess
    }

    @SuppressLint("ApplySharedPref")
    private fun clearPending() {
        prefs.edit().clear().commit()
    }

    private fun installedVersion(): Pair<String, Long> {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return (info.versionName ?: "?") to info.longVersionCode
    }

    private suspend fun send(nodeId: String, progress: UpdateProgress) {
        val sent = withTimeoutOrNull(10_000) {
            runCatching {
                Wearable.getMessageClient(context)
                    .sendMessage(nodeId, WearProtocol.PATH_UPDATE_PROGRESS, WearProtocol.encode(UpdateProgress.serializer(), progress))
                    .await()
            }.isSuccess
        }
        if (sent != true) graph.diagnostics.add("UPDATE", "Progress ${progress.stage} not sent to the phone")
    }

    private companion object {
        const val KEY_NODE = "node"
        const val KEY_REQUEST = "request"
        const val KEY_TARGET_CODE = "target_code"
        const val KEY_TARGET_NAME = "target_name"
        const val CHANNEL_ID = "updates"
        const val NOTIFICATION_ID = 42
    }
}

/** Receives the PackageInstaller session result started by [WatchUpdater]. */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        val pending = goAsync()
        val graph = context.graph
        graph.appScope.launch {
            try {
                graph.updater.onInstallStatus(status, confirm, message)
            } finally {
                pending.finish()
            }
        }
    }
}
