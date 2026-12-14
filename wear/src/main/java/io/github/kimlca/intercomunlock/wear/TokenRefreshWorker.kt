package io.github.kimlca.intercomunlock.wear

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Weekly token refresh, so the refresh token does not expire when the door is rarely opened
 * (Ring's refresh token lives about 30 days; every refresh issues a new one).
 *
 * Skips the refresh if the refresh token was renewed within the last [SKIP_IF_RENEWED_WITHIN_DAYS]
 * days anyway (e.g. by an unlock): every refresh invalidates the previous token at Ring, so
 * unnecessary refreshes are avoided. Runs through the same [TokenManager] mutex as unlocking.
 */
class TokenRefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val graph = applicationContext.graph
        graph.diagnostics.add("WORKER", "Periodic refresh check (attempt ${runAttemptCount + 1}), network: ${graph.networkDescription()}")
        val result = graph.tokens.refreshIfOlderThan(TimeUnit.DAYS.toMillis(SKIP_IF_RENEWED_WITHIN_DAYS))
        val (code, retry) = when (result) {
            is RefreshResult.Success -> "REFRESHED" to false
            is RefreshResult.Skipped -> "SKIPPED" to false
            RefreshResult.NotPaired -> "NOT_PAIRED" to false
            RefreshResult.NeedsRepairing -> "NEEDS_REPAIRING" to false
            // Network trouble, rate limit, server error: the old token is still valid, try later.
            is RefreshResult.Failed -> "ERROR ${result.error.javaClass.simpleName}" to true
        }
        val detail = when (result) {
            is RefreshResult.Skipped -> ", refresh token renewed ${formatAge(System.currentTimeMillis() - result.renewedAt)} ago"
            is RefreshResult.Failed -> ", ${result.error.message}, retrying later"
            else -> ""
        }
        graph.diagnostics.add("WORKER", "Result: $code$detail")
        graph.recordWorkerRun(code)
        graph.publishStatus()
        return if (retry) Result.retry() else Result.success()
    }

    companion object {
        private const val UNIQUE_NAME = "weekly-token-refresh"
        private const val INTERVAL_DAYS = 7L
        const val SKIP_IF_RENEWED_WITHIN_DAYS = 3L

        /**
         * Idempotent: called on every app start. UPDATE keeps the existing schedule and only
         * applies changes to the request (e.g. after an app update).
         */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<TokenRefreshWorker>(INTERVAL_DAYS, TimeUnit.DAYS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.HOURS)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(UNIQUE_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        }

        private fun formatAge(ms: Long): String {
            val hours = TimeUnit.MILLISECONDS.toHours(ms)
            return if (hours < 48) "$hours h" else "${hours / 24} d"
        }
    }
}
