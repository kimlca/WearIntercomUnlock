package io.github.kimlca.intercomunlock.ring

/**
 * Errors from [RingClient].
 *
 * Messages are fixed English texts plus HTTP status codes only (technical, for logs and the
 * diagnostic report; the apps show localized texts). They never contain tokens, passwords,
 * 2FA codes or response bodies, so they are safe to store as `lastError`.
 */
sealed class RingException(message: String, cause: Throwable? = null) : Exception(message, cause) {

    /** No connection, DNS failure, timeout, etc. Nothing was changed on Ring's side. */
    class Network(cause: Throwable) : RingException("Network error: ${cause.javaClass.simpleName}", cause)

    /** Password login rejected: wrong e-mail or password. */
    class InvalidCredentials(val httpStatus: Int) :
        RingException("Wrong e-mail or password (HTTP $httpStatus)")

    /** The 2FA code was wrong or expired. Request a new one by logging in again without code. */
    class InvalidTwoFactorCode : RingException("Invalid 2FA code")

    /** The refresh token is no longer valid. The watch has to be paired again. */
    class InvalidRefreshToken(val httpStatus: Int) :
        RingException("Refresh token rejected (HTTP $httpStatus), pair again")

    /** The access token was rejected (HTTP 401). Refresh once and retry. */
    class Unauthorized : RingException("Access token rejected (HTTP 401)")

    /** HTTP 429, or Ring's limit of 10 2FA codes per 10 minutes. */
    class RateLimited(val retryAfterSeconds: Long?) :
        RingException("Too many requests, try again later" + (retryAfterSeconds?.let { " (in $it s)" } ?: ""))

    /** HTTP 2xx, but the intercom reported a non-zero result code. */
    class UnlockRejected(val resultCode: Int) : RingException("Intercom rejected the unlock (code $resultCode)")

    /** Any other non-2xx status. */
    class Http(val httpStatus: Int) : RingException("Unexpected response from Ring (HTTP $httpStatus)")

    /** HTTP 2xx, but the body was not what we expected (e.g. missing refresh token). */
    class InvalidResponse(detail: String) : RingException("Invalid response from Ring: $detail")
}
