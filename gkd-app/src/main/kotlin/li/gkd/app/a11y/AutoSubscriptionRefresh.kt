package li.gkd.app.a11y

import kotlinx.coroutines.Job
import li.gkd.app.data.subscription.SubscriptionResult

/** Owns the launcher-event admission and the whole asynchronous refresh lifetime. */
internal class AutoSubscriptionRefresh(
    private val interval: () -> Long,
    private val minimumInterval: Long,
    private val elapsedNow: () -> Long,
    private val wallNow: () -> Long,
    private val launch: (suspend () -> Unit) -> Job,
    private val refresh: suspend () -> SubscriptionResult,
    initialLastAttemptMillis: () -> Long? = { null },
    private val persistLastAttemptMillis: (Long) -> Unit = {},
) {
    private val lock = Any()
    // Only epoch milliseconds survive reboot. Project the age once onto this process's
    // monotonic clock, including attempts before this boot (negative elapsed time).
    // Legacy uptime values consequently look decades old and expire on first use.
    private var lastAttemptElapsed = initialLastAttemptMillis()?.let { previous ->
        val wall = wallNow()
        if (previous in 0L..wall) elapsedNow() - (wall - previous) else null
    }
    private var pending: Attempt? = null

    fun onEvent(packageName: CharSequence?, launcherPackage: String) {
        if (packageName != launcherPackage) return
        val requestedInterval = interval()
        if (requestedInterval <= 0) return
        val attempt = synchronized(lock) {
            if (pending != null) return
            val elapsed = elapsedNow()
            val previous = lastAttemptElapsed
            val interval = requestedInterval.coerceAtLeast(minimumInterval)
            if (previous != null && previous in (elapsed - interval)..elapsed) return
            Attempt(elapsed, wallNow()).also { pending = it }
        }
        try {
            launch {
                try {
                    if (refresh() !is SubscriptionResult.Busy) {
                        synchronized(lock) { lastAttemptElapsed = attempt.elapsed }
                        persistLastAttemptMillis(attempt.wall)
                    }
                } finally {
                    finish(attempt)
                }
            }.invokeOnCompletion { finish(attempt) } // Also releases a job cancelled before it starts.
        } catch (e: Throwable) {
            finish(attempt)
            throw e
        }
    }

    private class Attempt(val elapsed: Long, val wall: Long)

    private fun finish(attempt: Attempt) = synchronized(lock) {
        if (pending === attempt) pending = null
    }
}
