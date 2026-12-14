package io.github.kimlca.intercomunlock.wear

import android.content.Context
import android.os.Build
import io.github.kimlca.intercomunlock.diagnostics.DiagnosticLog
import io.github.kimlca.intercomunlock.diagnostics.DiagnosticReport
import io.github.kimlca.intercomunlock.ring.HttpExchange
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persistent diagnostic log of the watch (survives process restarts, last 150 events) and the
 * report the phone requests via `/diagnostics/request`.
 */
class WatchDiagnostics(context: Context) {
    private val file = File(context.filesDir, "diagnostics.json")
    private val log = DiagnosticLog(maxEvents = 150)

    init {
        try {
            if (file.exists()) {
                log.restore(WearProtocol.json.decodeFromString(DiagnosticLog.Snapshot.serializer(), file.readText()))
            }
        } catch (e: Exception) {
            log.add("DIAGNOSTICS", "Old log not readable: ${e.javaClass.simpleName}")
        }
    }

    fun add(category: String, message: String) {
        log.add(category, message)
        persist()
    }

    fun add(exchange: HttpExchange) {
        log.add(exchange)
        persist()
    }

    @Synchronized
    private fun persist() {
        try {
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(WearProtocol.json.encodeToString(DiagnosticLog.Snapshot.serializer(), log.snapshot()))
            tmp.renameTo(file)
        } catch (_: Exception) {
            // Diagnostics must never break the app; the event stays in memory.
        }
    }

    fun buildReport(
        appVersion: String,
        status: WatchStatus,
        credentials: WatchCredentials?,
        network: String,
        lastWorkerAt: Long? = null,
        lastWorkerResult: String? = null,
    ): String {
        val dateTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
        val time = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.ROOT)
        fun at(ms: Long?) = ms?.let { dateTime.format(Date(it)) } ?: "-"
        val snapshot = log.snapshot()
        return DiagnosticReport.build(
            title = "Watch",
            header = listOf(
                "App" to appVersion,
                "Watch" to "${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE}/${Build.VERSION.SDK_INT}",
                "Created" to dateTime.format(Date()),
                "Network" to network,
            ),
            summary = listOf(
                "Paired" to if (credentials == null) "no" else "yes, '${credentials.deviceName}' (id=${credentials.deviceId})",
                "hardware_id" to (credentials?.hardwareId ?: "-"),
                "Needs re-pairing" to if (status.needsRepairing) "YES" else "no",
                "Access token valid until" to at(credentials?.accessTokenExpiresAt),
                "Refresh token renewed" to at(credentials?.refreshTokenRenewedAt),
                "Last unlock" to "${at(status.lastUnlockAt)} ${status.lastUnlockResult ?: ""}".trim(),
                "Last error" to (status.lastError ?: "-"),
                "Periodic refresh" to if (lastWorkerAt == null) "not run yet" else "${at(lastWorkerAt)} $lastWorkerResult",
            ),
            events = snapshot.events,
            droppedEvents = snapshot.dropped,
            formatTime = { time.format(Date(it)) },
            secrets = listOfNotNull(credentials?.accessToken, credentials?.refreshToken),
        )
    }
}
