package io.github.kimlca.intercomunlock.wear

import io.github.kimlca.intercomunlock.ring.RingClient
import io.github.kimlca.intercomunlock.ring.RingException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/** Everything the watch stores. Encrypted at rest on the watch. */
@Serializable
data class WatchCredentials(
    val refreshToken: String,
    val accessToken: String,
    val accessTokenExpiresAt: Long,
    val hardwareId: String,
    val deviceId: Long,
    val deviceName: String,
    val refreshTokenRenewedAt: Long,
    /** Ring rejected the refresh token (or a fresh access token): pair again on the phone. */
    val needsRepairing: Boolean = false,
) {
    override fun toString(): String =
        "WatchCredentials(deviceId=$deviceId, deviceName=$deviceName, needsRepairing=$needsRepairing, tokens=<redacted>)"

    companion object {
        fun fromPairing(payload: PairingPayload, now: Long) = WatchCredentials(
            refreshToken = payload.refreshToken,
            accessToken = payload.accessToken,
            accessTokenExpiresAt = payload.accessTokenExpiresAt,
            hardwareId = payload.hardwareId,
            deviceId = payload.deviceId,
            deviceName = payload.deviceName,
            refreshTokenRenewedAt = now,
        )
    }
}

/** Persistent storage for [WatchCredentials]. [save] must be durable when it returns. */
interface CredentialStore {
    suspend fun load(): WatchCredentials?
    suspend fun save(credentials: WatchCredentials)
    suspend fun clear()
}

sealed interface UnlockResult {
    data class Success(val resultCode: Int?) : UnlockResult
    data object NotPaired : UnlockResult
    data object NeedsRepairing : UnlockResult
    data class Failed(val error: RingException) : UnlockResult
}

sealed interface RefreshResult {
    data class Success(val expiresAt: Long) : RefreshResult

    /** Not refreshed: the refresh token was renewed recently enough (at [renewedAt]). */
    data class Skipped(val renewedAt: Long) : RefreshResult
    data object NotPaired : RefreshResult
    data object NeedsRepairing : RefreshResult
    data class Failed(val error: RingException) : RefreshResult
}

/**
 * Owns the token rules from CLAUDE.md. Use exactly **one instance per process**: its [Mutex]
 * is what prevents two refreshes with the same refresh token (which would lock us out).
 *
 * - Every refresh runs under the mutex and is not cancellable once started.
 * - The new refresh token is persisted before the new access token is used.
 * - The access token is renewed proactively if it expires within [refreshMarginMs].
 * - On 401 from unlock: refresh once (unless someone else already did) and retry once.
 *   A second 401, or a refresh rejected with 400/401, sets `needsRepairing`.
 */
class TokenManager(
    private val store: CredentialStore,
    private val client: RingClient,
    private val clock: () -> Long = System::currentTimeMillis,
    private val refreshMarginMs: Long = 5 * 60_000L,
    /** Diagnostic events (category, message). Never receives secrets. */
    private val log: (String, String) -> Unit = { _, _ -> },
) {
    private val mutex = Mutex()

    private class NotPairedException : Exception()
    private class NeedsRepairingException : Exception()

    suspend fun unlock(): UnlockResult = try {
        val credentials = ensureFresh(force = false, rejectedAccessToken = null)
        val code = try {
            client.unlock(credentials.accessToken, credentials.hardwareId, credentials.deviceId)
        } catch (e: RingException.Unauthorized) {
            log("TOKEN", "Unlock: 401, refreshing once")
            val renewed = ensureFresh(force = false, rejectedAccessToken = credentials.accessToken)
            try {
                client.unlock(renewed.accessToken, renewed.hardwareId, renewed.deviceId)
            } catch (e: RingException.Unauthorized) {
                log("TOKEN", "Unlock: 401 again with a fresh token, re-pairing needed")
                markNeedsRepairing()
                throw NeedsRepairingException()
            }
        }
        UnlockResult.Success(code)
    } catch (e: NotPairedException) {
        UnlockResult.NotPaired
    } catch (e: NeedsRepairingException) {
        UnlockResult.NeedsRepairing
    } catch (e: RingException.InvalidRefreshToken) {
        UnlockResult.NeedsRepairing
    } catch (e: RingException) {
        UnlockResult.Failed(e)
    }

    /** Renews the tokens now, regardless of expiry (diagnostics). */
    suspend fun refreshNow(): RefreshResult = refresh(skipIfRenewedWithinMs = null)

    /**
     * Keeps the refresh token alive with rare use (weekly worker): renews the tokens unless the
     * refresh token was already renewed within [maxAgeMs], e.g. by an unlock. Every refresh
     * invalidates the previous token at Ring, so unnecessary refreshes are avoided.
     */
    suspend fun refreshIfOlderThan(maxAgeMs: Long): RefreshResult = refresh(skipIfRenewedWithinMs = maxAgeMs)

    private suspend fun refresh(skipIfRenewedWithinMs: Long?): RefreshResult = try {
        val fresh = ensureFresh(force = true, rejectedAccessToken = null, skipIfRenewedWithinMs = skipIfRenewedWithinMs)
        if (fresh.refreshed) {
            RefreshResult.Success(fresh.credentials.accessTokenExpiresAt)
        } else {
            RefreshResult.Skipped(fresh.credentials.refreshTokenRenewedAt)
        }
    } catch (e: NotPairedException) {
        RefreshResult.NotPaired
    } catch (e: NeedsRepairingException) {
        RefreshResult.NeedsRepairing
    } catch (e: RingException.InvalidRefreshToken) {
        RefreshResult.NeedsRepairing
    } catch (e: RingException) {
        RefreshResult.Failed(e)
    }

    /** Stores new credentials from a pairing. Runs under the mutex so no refresh overlaps. */
    suspend fun pair(credentials: WatchCredentials) = mutex.withLock {
        withContext(NonCancellable) { store.save(credentials) }
        log("TOKEN", "Paired with '${credentials.deviceName}' (id=${credentials.deviceId})")
    }

    suspend fun unpair() = mutex.withLock {
        withContext(NonCancellable) { store.clear() }
        log("TOKEN", "Pairing removed")
    }

    suspend fun current(): WatchCredentials? = mutex.withLock { store.load() }

    /**
     * Returns credentials with a usable access token.
     *
     * @param force refresh even if the access token is still valid
     * @param rejectedAccessToken refresh only if this is still the stored access token
     *   (otherwise another caller already refreshed after the same 401)
     */
    private suspend fun ensureFresh(force: Boolean, rejectedAccessToken: String?): WatchCredentials =
        ensureFresh(force, rejectedAccessToken, skipIfRenewedWithinMs = null).credentials

    private class Fresh(val credentials: WatchCredentials, val refreshed: Boolean)

    /** @param skipIfRenewedWithinMs with [force]: skip if the refresh token is younger than this */
    private suspend fun ensureFresh(
        force: Boolean,
        rejectedAccessToken: String?,
        skipIfRenewedWithinMs: Long?,
    ): Fresh = mutex.withLock {
        val credentials = store.load() ?: throw NotPairedException()
        if (credentials.needsRepairing) throw NeedsRepairingException()
        val needsRefresh = when {
            rejectedAccessToken != null -> credentials.accessToken == rejectedAccessToken
            force && skipIfRenewedWithinMs != null -> clock() - credentials.refreshTokenRenewedAt >= skipIfRenewedWithinMs
            force -> true
            else -> credentials.accessTokenExpiresAt - clock() < refreshMarginMs
        }
        if (!needsRefresh) return@withLock Fresh(credentials, refreshed = false)
        Fresh(refreshLocked(credentials), refreshed = true)
    }

    /** Caller holds [mutex]. Not cancellable: a cancelled refresh could lose the rotated token. */
    private suspend fun refreshLocked(credentials: WatchCredentials): WatchCredentials =
        withContext(NonCancellable) {
            log("TOKEN", "Refresh started")
            val tokens = try {
                client.refresh(credentials.refreshToken, credentials.hardwareId)
            } catch (e: RingException.InvalidRefreshToken) {
                log("TOKEN", "Refresh rejected (HTTP ${e.httpStatus}), re-pairing needed")
                store.save(credentials.copy(needsRepairing = true))
                throw e
            } catch (e: RingException) {
                log("TOKEN", "Refresh failed: ${e.javaClass.simpleName}, keeping the old token")
                throw e
            }
            val now = clock()
            val renewed = credentials.copy(
                refreshToken = tokens.refreshToken,
                accessToken = tokens.accessToken,
                accessTokenExpiresAt = now + tokens.expiresInSeconds * 1000,
                refreshTokenRenewedAt = now,
            )
            // Persist first: Ring has already invalidated the old refresh token.
            store.save(renewed)
            log("TOKEN", "Refresh OK, access token valid for ${tokens.expiresInSeconds} s")
            renewed
        }

    private suspend fun markNeedsRepairing() = mutex.withLock {
        withContext(NonCancellable) {
            store.load()?.let { store.save(it.copy(needsRepairing = true)) }
        }
    }
}
