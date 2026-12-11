package io.github.kimlca.intercomunlock.diagnostics

import io.github.kimlca.intercomunlock.ring.HttpExchange

/**
 * In-memory event log for one diagnostic run. Thread-safe, capped at [maxEvents]
 * (the oldest events are dropped and counted).
 *
 * Never put tokens, passwords or 2FA codes into a message. [DiagnosticReport] redacts known
 * secrets again as a second line of defence, but that is not a reason to log them.
 */
class DiagnosticLog(
    private val maxEvents: Int = 300,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    data class Event(val timeMs: Long, val category: String, val message: String)

    private val lock = Any()
    private val buffer = ArrayDeque<Event>()
    private var droppedCount = 0

    val events: List<Event> get() = synchronized(lock) { buffer.toList() }
    val dropped: Int get() = synchronized(lock) { droppedCount }

    fun add(category: String, message: String) {
        synchronized(lock) {
            buffer.addLast(Event(clock(), category, message))
            while (buffer.size > maxEvents) {
                buffer.removeFirst()
                droppedCount++
            }
        }
    }

    fun add(exchange: HttpExchange) = add("HTTP", describe(exchange))

    fun clear() = synchronized(lock) {
        buffer.clear()
        droppedCount = 0
    }

    companion object {
        fun describe(exchange: HttpExchange): String = buildString {
            append(exchange.method).append(' ').append(exchange.path).append(" -> ")
            append(exchange.status?.toString() ?: "kein Response (${exchange.networkError})")
            append(" (").append(exchange.durationMs).append(" ms)")
            exchange.ringError?.let { append(" error=").append(it) }
        }
    }
}
