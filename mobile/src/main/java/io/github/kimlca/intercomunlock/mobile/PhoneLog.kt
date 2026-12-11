package io.github.kimlca.intercomunlock.mobile

import io.github.kimlca.intercomunlock.diagnostics.DiagnosticLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide diagnostic log of the phone app, shared by the watch screen and the watch
 * installer so the copied report contains both. Memory only; never put secrets in here.
 */
object PhoneLog {
    val log = DiagnosticLog()

    private val _events = MutableStateFlow<List<DiagnosticLog.Event>>(emptyList())
    val events: StateFlow<List<DiagnosticLog.Event>> = _events.asStateFlow()

    fun add(category: String, message: String) {
        log.add(category, message)
        _events.value = log.events
    }

    fun add(exchange: io.github.kimlca.intercomunlock.ring.HttpExchange) {
        log.add(exchange)
        _events.value = log.events
    }
}
