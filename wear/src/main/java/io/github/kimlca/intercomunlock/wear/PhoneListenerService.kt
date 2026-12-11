package io.github.kimlca.intercomunlock.wear

import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer

/**
 * Handles messages from the phone app. Runs on a background thread provided by
 * [WearableListenerService]; the service stays alive until [onMessageReceived] returns.
 */
class PhoneListenerService : WearableListenerService() {

    override fun onMessageReceived(event: MessageEvent) {
        val graph = graph
        runBlocking {
            try {
                when (event.path) {
                    WearProtocol.PATH_PAIRING -> handlePairing(graph, event)
                    WearProtocol.PATH_UNPAIR -> {
                        graph.tokens.unpair()
                        graph.publishStatus()
                    }
                    WearProtocol.PATH_UNLOCK_TEST -> handleUnlockTest(graph, event)
                    WearProtocol.PATH_DIAGNOSTICS_REQUEST -> {
                        val request = WearProtocol.decode(RequestId.serializer(), event.data)
                        graph.diagnostics.add("HANDY", "Diagnosebericht angefordert")
                        reply(graph, event, WearProtocol.PATH_DIAGNOSTICS_REPORT, DiagnosticsReply.serializer(),
                            DiagnosticsReply(request.requestId, graph.buildReport()))
                    }
                }
            } catch (e: Exception) {
                // Class name only: messages of foreign exceptions may contain anything.
                graph.diagnostics.add("HANDY", "Fehler bei ${event.path}: ${e.javaClass.name}")
            }
        }
    }

    private suspend fun handlePairing(graph: WatchGraph, event: MessageEvent) {
        val payload = WearProtocol.decode(PairingPayload.serializer(), event.data)
        graph.diagnostics.add("KOPPLUNG", "Kopplung empfangen (${payload.pairingId.take(8)})")
        val ack = try {
            graph.tokens.pair(WatchCredentials.fromPairing(payload, System.currentTimeMillis()))
            PairingAck(payload.pairingId, success = true)
        } catch (e: Exception) {
            graph.diagnostics.add("KOPPLUNG", "Speichern fehlgeschlagen: ${e.javaClass.name}")
            PairingAck(payload.pairingId, success = false, error = "Speichern fehlgeschlagen (${e.javaClass.simpleName})")
        }
        // Ack only after the credentials are durably stored.
        reply(graph, event, WearProtocol.PATH_PAIRING_ACK, PairingAck.serializer(), ack)
        graph.publishStatus()
    }

    private suspend fun handleUnlockTest(graph: WatchGraph, event: MessageEvent) {
        val request = WearProtocol.decode(RequestId.serializer(), event.data)
        val result = graph.unlockAsync("Test vom Handy").await()
        graph.vibrate(success = result is UnlockResult.Success)
        val (success, message) = when (result) {
            is UnlockResult.Success -> true to "Uhr hat geöffnet (result.code=${result.resultCode ?: "-"})"
            UnlockResult.NotPaired -> false to "Uhr ist nicht gekoppelt"
            UnlockResult.NeedsRepairing -> false to "Uhr muss neu eingerichtet werden"
            is UnlockResult.Failed -> false to (result.error.message ?: result.error.javaClass.simpleName)
        }
        reply(graph, event, WearProtocol.PATH_UNLOCK_TEST_RESULT, UnlockTestResult.serializer(),
            UnlockTestResult(request.requestId, success, message))
    }

    private suspend fun <T> reply(
        graph: WatchGraph,
        event: MessageEvent,
        path: String,
        serializer: KSerializer<T>,
        value: T,
    ) {
        val sent = withTimeoutOrNull(10_000) {
            runCatching {
                Wearable.getMessageClient(this@PhoneListenerService).sendMessage(event.sourceNodeId, path, WearProtocol.encode(serializer, value)).await()
            }.isSuccess
        }
        if (sent != true) graph.diagnostics.add("HANDY", "Antwort $path nicht gesendet")
    }
}
