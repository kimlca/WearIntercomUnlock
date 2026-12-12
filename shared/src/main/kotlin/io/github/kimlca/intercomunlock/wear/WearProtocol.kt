package io.github.kimlca.intercomunlock.wear

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Names and payloads shared by the phone and the watch app over the Wear OS Data Layer.
 * Changing anything here is a protocol change: release both apps together.
 *
 * | Path                    | Client  | Direction     | Payload                 |
 * |-------------------------|---------|---------------|-------------------------|
 * | `/pairing`              | Message | phone → watch | [PairingPayload]        |
 * | `/pairing/ack`          | Message | watch → phone | [PairingAck]            |
 * | `/unpair`               | Message | phone → watch | [RequestId]             |
 * | `/unlock-test`          | Message | phone → watch | [RequestId]             |
 * | `/unlock-test/result`   | Message | watch → phone | [UnlockTestResult]      |
 * | `/diagnostics/request`  | Message | phone → watch | [RequestId]             |
 * | `/diagnostics/report`   | Message | watch → phone | [DiagnosticsReply]      |
 * | `/status`               | Data    | watch → phone | [WatchStatus] (no secrets) |
 *
 * Tokens only ever travel in `/pairing`, as a message (not a DataItem, which would be synced
 * and persisted by Google Play services).
 */
object WearProtocol {
    /** Capability advertised by the watch app (res/values/wear.xml). */
    const val CAPABILITY_WATCH = "intercom_unlock_watch"

    const val PATH_PAIRING = "/pairing"
    const val PATH_PAIRING_ACK = "/pairing/ack"
    const val PATH_UNPAIR = "/unpair"
    const val PATH_UNLOCK_TEST = "/unlock-test"
    const val PATH_UNLOCK_TEST_RESULT = "/unlock-test/result"
    const val PATH_DIAGNOSTICS_REQUEST = "/diagnostics/request"
    const val PATH_DIAGNOSTICS_REPORT = "/diagnostics/report"
    const val PATH_STATUS = "/status"

    /** DataItem key under [PATH_STATUS] holding the [WatchStatus] JSON. */
    const val STATUS_KEY = "json"

    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    // Explicit serializers (e.g. `PairingPayload.serializer()`), so the app modules do not need
    // the serialization compiler plugin.
    fun <T> encode(serializer: KSerializer<T>, value: T): ByteArray =
        json.encodeToString(serializer, value).encodeToByteArray()

    fun <T> decode(serializer: KSerializer<T>, bytes: ByteArray): T =
        json.decodeFromString(serializer, bytes.decodeToString())
}

/** Tokens and intercom for the watch. Sent once per pairing. */
@Serializable
data class PairingPayload(
    val pairingId: String,
    val refreshToken: String,
    val accessToken: String,
    val accessTokenExpiresAt: Long,
    val hardwareId: String,
    val deviceId: Long,
    val deviceName: String,
) {
    override fun toString(): String =
        "PairingPayload(pairingId=$pairingId, deviceId=$deviceId, deviceName=$deviceName, tokens=<redacted>)"
}

@Serializable
data class PairingAck(
    val pairingId: String,
    val success: Boolean,
    /** Sanitized error text (no secrets) if [success] is false. */
    val error: String? = null,
)

@Serializable
data class RequestId(val requestId: String)

@Serializable
data class UnlockTestResult(
    val requestId: String,
    val success: Boolean,
    /** Short German text for the phone UI, no secrets. */
    val message: String,
)

@Serializable
data class DiagnosticsReply(
    val requestId: String,
    /** Full plain-text watch report (see DiagnosticReport), already redacted. */
    val report: String,
)

/** Watch state for the phone. Contains no secrets. Times are epoch milliseconds. */
@Serializable
data class WatchStatus(
    val paired: Boolean,
    val deviceName: String? = null,
    val lastUnlockAt: Long? = null,
    /** Code, not localized: "OK", "NOT_PAIRED", "NEEDS_REPAIRING" or "ERROR <exception class>". */
    val lastUnlockResult: String? = null,
    val lastError: String? = null,
    val refreshTokenRenewedAt: Long? = null,
    val accessTokenExpiresAt: Long? = null,
    val needsRepairing: Boolean = false,
    val appVersion: String? = null,
    val updatedAt: Long = 0,
)
