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
 * | `/update/request`       | Message | phone → watch | [RequestId]             |
 * | `/update/progress`      | Message | watch → phone | [UpdateProgress] (several per request) |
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
    const val PATH_UPDATE_REQUEST = "/update/request"
    const val PATH_UPDATE_PROGRESS = "/update/progress"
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

/**
 * Progress of a watch self-update started by the phone. The watch sends several of these for one
 * request; [stage] is one of [UpdateStage]. Not localized; the phone shows its own texts.
 */
@Serializable
data class UpdateProgress(
    val requestId: String,
    val stage: String,
    /** Version of the release being installed, or of the watch app if up to date. */
    val version: String? = null,
    val percent: Int? = null,
    /** Technical detail for errors (English, no secrets). */
    val detail: String? = null,
)

object UpdateStage {
    const val CHECKING = "CHECKING"
    const val UP_TO_DATE = "UP_TO_DATE"
    const val DOWNLOADING = "DOWNLOADING"
    const val INSTALLING = "INSTALLING"
    /** Android wants a confirmation: the watch shows a notification to tap. */
    const val CONFIRM_ON_WATCH = "CONFIRM_ON_WATCH"
    /** "Install unknown apps" is not allowed for the watch app (set it via the Wi-Fi setup). */
    const val INSTALLS_NOT_ALLOWED = "INSTALLS_NOT_ALLOWED"
    /** Confirmation needed, but notifications are not allowed (set them via the Wi-Fi setup). */
    const val NOTIFICATIONS_NOT_ALLOWED = "NOTIFICATIONS_NOT_ALLOWED"
    const val DONE = "DONE"
    const val FAILED = "FAILED"
}
