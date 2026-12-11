package io.github.kimlca.intercomunlock.diagnostics

import io.github.kimlca.intercomunlock.ring.HttpExchange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticReportTest {
    private var now = 0L
    private val log = DiagnosticLog(maxEvents = 3, clock = { now })

    @Test
    fun `log drops oldest events and counts them`() {
        repeat(5) {
            now = it.toLong()
            log.add("T", "event $it")
        }
        assertEquals(listOf("event 2", "event 3", "event 4"), log.events.map { it.message })
        assertEquals(2, log.dropped)
    }

    @Test
    fun `http exchange description`() {
        assertEquals(
            "POST /oauth/token -> 412 (230 ms)",
            DiagnosticLog.describe(HttpExchange("POST", "/oauth/token", 412, 230, null, null)),
        )
        assertEquals(
            "GET /clients_api/ring_devices -> kein Response (UnknownHostException) (5 ms)",
            DiagnosticLog.describe(HttpExchange("GET", "/clients_api/ring_devices", null, 5, "UnknownHostException", null)),
        )
        assertEquals(
            "POST /oauth/token -> 400 (80 ms) error=invalid_grant",
            DiagnosticLog.describe(HttpExchange("POST", "/oauth/token", 400, 80, null, "invalid_grant")),
        )
    }

    @Test
    fun `report format`() {
        log.add("LOGIN", "ok")
        val report = DiagnosticReport.build(
            title = "Ring-Test",
            header = listOf("App" to "0.1.0 (1)"),
            summary = listOf("Login" to "OK"),
            events = log.events,
            droppedEvents = 0,
            formatTime = { "12:00:00.000" },
        )
        assertEquals(
            """
            INTERCOM UNLOCK | RING-TEST v1
            App: 0.1.0 (1)

            ERGEBNIS
            Login: OK

            EREIGNISSE (1)
            12:00:00.000 LOGIN ok

            """.trimIndent(),
            report,
        )
    }

    @Test
    fun `report redacts known secrets`() {
        log.add("BUG", "token=ACCESS-123456 password=hunter22 code=123456")
        val report = DiagnosticReport.build(
            title = "x",
            header = emptyList(),
            summary = emptyList(),
            events = log.events,
            droppedEvents = 0,
            formatTime = { "t" },
            secrets = listOf("ACCESS-123456", "hunter22", "123456", null, "ab"),
        )
        assertFalse("ACCESS" in report || "hunter22" in report || "123456" in report, report)
        assertTrue("token=*** password=*** code=***" in report, report)
    }
}
