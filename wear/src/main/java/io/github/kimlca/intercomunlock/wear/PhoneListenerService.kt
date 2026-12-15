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
                    WearProtocol.PATH_UPDATE_REQUEST -> {
                        val request = WearProtocol.decode(RequestId.serializer(), event.data)
                        graph.updater.update(event.sourceNodeId, request.requestId)
                    }
                    WearProtocol.PATH_DIAGNOSTICS_REQUEST -> {
                        val request = WearProtocol.decode(RequestId.serializer(), event.data)
                        graph.diagnostics.add("PHONE", "Diagnostic report requested")
                        reply(graph, event, WearProtocol.PATH_DIAGNOSTICS_REPORT, DiagnosticsReply.serializer(),
                            DiagnosticsReply(request.requestId, graph.buildReport()))
                    }
                }
            } catch (e: Exception) {
                // Class name only: messages of foreign exceptions may contain anything.
                graph.diagnostics.add("PHONE", "Error handling ${event.path}: ${e.javaClass.name}")
            }
        }
    }

    private suspend fun handlePairing(graph: WatchGraph, event: MessageEvent) {
        val payload = WearProtocol.decode(PairingPayload.serializer(), event.data)
        graph.diagnostics.add("PAIRING", "Pairing received (${payload.pairingId.take(8)})")
        val ack = try {
            graph.tokens.pair(WatchCredentials.fromPairing(payload, System.currentTimeMillis()))
            PairingAck(payload.pairingId, success = true)
        } catch (e: Exception) {
            graph.diagnostics.add("PAIRING", "Saving failed: ${e.javaClass.name}")
            PairingAck(payload.pairingId, success = false, error = "Saving failed (${e.javaClass.simpleName})")
        }
        // Ack only after the credentials are durably stored.
        reply(graph, event, WearProtocol.PATH_PAIRING_ACK, PairingAck.serializer(), ack)
        graph.publishStatus()
    }

    private suspend fun handleUnlockTest(graph: WatchGraph, event: MessageEvent) {
        val request = WearProtocol.decode(RequestId.serializer(), event.data)
        val result = graph.unlockAsync("test from phone").await()
        graph.vibrate(success = result is UnlockResult.Success)
        val (success, message) = when (result) {
            is UnlockResult.Success -> true to getString(R.string.test_opened, result.resultCode?.toString() ?: "-")
            UnlockResult.NotPaired -> false to getString(R.string.test_not_paired)
            UnlockResult.NeedsRepairing -> false to getString(R.string.test_needs_repairing)
            is UnlockResult.Failed -> false to getString(R.string.test_failed, result.error.message ?: result.error.javaClass.simpleName)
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
        if (sent != true) graph.diagnostics.add("PHONE", "Reply $path not sent")
    }
}
