package io.github.kimlca.intercomunlock.diagnostics

/**
 * Builds the plain-text report the user copies and sends back for debugging.
 *
 * Format:
 * ```
 * INTERCOM UNLOCK | <TITLE> v1
 * <key>: <value>            (header lines)
 *
 * ERGEBNIS
 * <key>: <value>            (summary lines)
 *
 * EREIGNISSE (n, m verworfen)
 * HH:mm:ss.SSS CATEGORY message
 * ```
 */
object DiagnosticReport {
    const val FORMAT_VERSION = 1
    private const val REDACTED = "***"

    fun build(
        title: String,
        header: List<Pair<String, String>>,
        summary: List<Pair<String, String>>,
        events: List<DiagnosticLog.Event>,
        droppedEvents: Int,
        formatTime: (Long) -> String,
        secrets: Collection<String?> = emptyList(),
    ): String {
        val text = buildString {
            appendLine("INTERCOM UNLOCK | ${title.uppercase()} v$FORMAT_VERSION")
            header.forEach { (key, value) -> appendLine("$key: $value") }
            appendLine()
            appendLine("ERGEBNIS")
            if (summary.isEmpty()) appendLine("(noch nichts getestet)")
            summary.forEach { (key, value) -> appendLine("$key: $value") }
            appendLine()
            append("EREIGNISSE (").append(events.size)
            if (droppedEvents > 0) append(", ").append(droppedEvents).append(" ältere verworfen")
            appendLine(")")
            events.forEach { appendLine("${formatTime(it.timeMs)} ${it.category} ${it.message}") }
        }
        return redact(text, secrets)
    }

    /**
     * Replaces every occurrence of a known secret with `***`. Secrets shorter than 4 characters
     * are ignored, otherwise e.g. a short code could blank out unrelated digits.
     */
    fun redact(text: String, secrets: Collection<String?>): String =
        secrets.filterNotNull()
            .filter { it.length >= 4 }
            .sortedByDescending { it.length }
            .fold(text) { acc, secret -> acc.replace(secret, REDACTED) }
}
