package io.github.kimlca.intercomunlock.ring

/**
 * Errors from [RingClient].
 *
 * Messages are fixed texts plus HTTP status codes only. They never contain tokens, passwords,
 * 2FA codes or response bodies, so they are safe to store as `lastError` and to show in the UI.
 */
sealed class RingException(message: String, cause: Throwable? = null) : Exception(message, cause) {

    /** No connection, DNS failure, timeout, etc. Nothing was changed on Ring's side. */
    class Network(cause: Throwable) : RingException("Netzwerkfehler: ${cause.javaClass.simpleName}", cause)

    /** Password login rejected: wrong e-mail or password. */
    class InvalidCredentials(val httpStatus: Int) :
        RingException("E-Mail oder Passwort falsch (HTTP $httpStatus)")

    /** The 2FA code was wrong or expired. Request a new one by logging in again without code. */
    class InvalidTwoFactorCode : RingException("2FA-Code ungültig")

    /** The refresh token is no longer valid. The watch has to be paired again. */
    class InvalidRefreshToken(val httpStatus: Int) :
        RingException("Refresh-Token ungültig (HTTP $httpStatus), neu einrichten")

    /** The access token was rejected (HTTP 401). Refresh once and retry. */
    class Unauthorized : RingException("Access-Token abgelehnt (HTTP 401)")

    /** HTTP 429, or Ring's limit of 10 2FA codes per 10 minutes. */
    class RateLimited(val retryAfterSeconds: Long?) :
        RingException("Zu viele Anfragen, später erneut versuchen" + (retryAfterSeconds?.let { " (in $it s)" } ?: ""))

    /** HTTP 2xx, but the intercom reported a non-zero result code. */
    class UnlockRejected(val resultCode: Int) : RingException("Intercom hat das Öffnen abgelehnt (Code $resultCode)")

    /** Any other non-2xx status. */
    class Http(val httpStatus: Int) : RingException("Unerwartete Antwort von Ring (HTTP $httpStatus)")

    /** HTTP 2xx, but the body was not what we expected (e.g. missing refresh token). */
    class InvalidResponse(detail: String) : RingException("Ungültige Antwort von Ring: $detail")
}
