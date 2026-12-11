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
            log.add("DIAGNOSE", "Altes Protokoll nicht lesbar: ${e.javaClass.simpleName}")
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
    ): String {
        val dateTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.GERMANY)
        val time = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.GERMANY)
        fun at(ms: Long?) = ms?.let { dateTime.format(Date(it)) } ?: "-"
        val snapshot = log.snapshot()
        return DiagnosticReport.build(
            title = "Uhr",
            header = listOf(
                "App" to appVersion,
                "Uhr" to "${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE}/${Build.VERSION.SDK_INT}",
                "Erstellt" to dateTime.format(Date()),
                "Netzwerk" to network,
            ),
            summary = listOf(
                "Gekoppelt" to if (credentials == null) "nein" else "ja, '${credentials.deviceName}' (id=${credentials.deviceId})",
                "hardware_id" to (credentials?.hardwareId ?: "-"),
                "Neu einrichten nötig" to if (status.needsRepairing) "JA" else "nein",
                "Access-Token gültig bis" to at(credentials?.accessTokenExpiresAt),
                "Refresh-Token erneuert" to at(credentials?.refreshTokenRenewedAt),
                "Letztes Öffnen" to "${at(status.lastUnlockAt)} ${status.lastUnlockResult ?: ""}".trim(),
                "Letzter Fehler" to (status.lastError ?: "-"),
            ),
            events = snapshot.events,
            droppedEvents = snapshot.dropped,
            formatTime = { time.format(Date(it)) },
            secrets = listOfNotNull(credentials?.accessToken, credentials?.refreshToken),
        )
    }
}
