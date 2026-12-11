package io.github.kimlca.intercomunlock.wear

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlinx.coroutines.launch

/**
 * Opening the app = opening the door: start unlock, show a small spinner, vibrate, close.
 *
 * - success: short-short vibration
 * - error: long vibration
 * - not paired / needs re-pairing: short text instead of the vibration
 *
 * The unlock runs in the app scope, so leaving the activity does not cancel it.
 */
class UnlockActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showProgress()

        val graph = graph
        val unlock = graph.unlockAsync("App")
        graph.appScope.launch {
            val result = unlock.await()
            runOnUiThread { onResult(result) }
        }
    }

    private fun onResult(result: UnlockResult) {
        when (result) {
            is UnlockResult.Success -> {
                graph.vibrate(success = true)
                finishNow()
            }
            is UnlockResult.Failed -> {
                graph.vibrate(success = false)
                finishNow()
            }
            UnlockResult.NotPaired -> showMessage("Nicht eingerichtet.\nAm Handy koppeln.")
            UnlockResult.NeedsRepairing -> showMessage("Am Handy neu einrichten.")
        }
    }

    private fun finishNow() {
        if (!isFinishing && !isDestroyed) finish()
    }

    private fun showProgress() {
        setContentView(
            FrameLayout(this).apply {
                addView(
                    ProgressBar(this@UnlockActivity).apply { isIndeterminate = true },
                    FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER),
                )
            },
        )
    }

    private fun showMessage(text: String) {
        if (isFinishing || isDestroyed) return
        setContentView(
            FrameLayout(this).apply {
                setBackgroundColor(Color.BLACK)
                addView(
                    TextView(this@UnlockActivity).apply {
                        this.text = text
                        textSize = 16f
                        gravity = Gravity.CENTER
                        setTextColor(Color.WHITE)
                        setPadding(dp(24), dp(24), dp(24), dp(24))
                    },
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT,
                    ),
                )
            },
        )
        handler.postDelayed(::finishNow, MESSAGE_DURATION_MS)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val MESSAGE_DURATION_MS = 3_000L
    }
}
