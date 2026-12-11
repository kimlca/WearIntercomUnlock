package io.github.kimlca.intercomunlock.ring

/**
 * Tokens returned by Ring's OAuth endpoint.
 *
 * [toString] is redacted on purpose so tokens never end up in logs or crash messages.
 */
class RingTokens(
    val accessToken: String,
    /** Ring rotates this on every refresh. The previous value is invalid as soon as this one exists. */
    val refreshToken: String,
    /** Lifetime of [accessToken] in seconds, as reported by Ring. Never assume a fixed value. */
    val expiresInSeconds: Long,
) {
    override fun toString(): String = "RingTokens(expiresInSeconds=$expiresInSeconds, tokens=<redacted>)"
}

sealed interface LoginResult {
    class Success(val tokens: RingTokens) : LoginResult {
        override fun toString(): String = "LoginResult.Success($tokens)"
    }

    /**
     * Ring wants a 2FA code (HTTP 412). Repeat [RingClient.login] with the same hardware ID and the code.
     *
     * @property method how the code is delivered, if Ring said so
     * @property maskedPhone masked phone number for SMS delivery, if Ring sent one
     */
    data class TwoFactorRequired(
        val method: TwoFactorMethod?,
        val maskedPhone: String?,
    ) : LoginResult
}

enum class TwoFactorMethod {
    SMS,
    EMAIL,
    TOTP,
    ;

    internal companion object {
        fun fromRing(value: String?): TwoFactorMethod? = when (value?.lowercase()) {
            "sms" -> SMS
            "email" -> EMAIL
            "totp" -> TOTP
            else -> null
        }
    }
}

/** A Ring Intercom from the device list. */
data class RingIntercom(
    /** Ring device ID, used in the unlock URL. */
    val id: Long,
    /** Name the user gave the device in the Ring app (`description`). */
    val name: String,
    /** e.g. `intercom_handset_audio` or `intercom_handset_video`. */
    val kind: String,
)
