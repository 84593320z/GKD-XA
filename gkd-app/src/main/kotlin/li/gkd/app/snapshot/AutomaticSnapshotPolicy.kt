package li.gkd.app.snapshot

import android.os.SystemClock

internal object AutomaticSnapshotPolicy {
    const val MIN_INTERVAL_MILLIS = 5 * 60 * 1000L
    const val MAX_SNAPSHOT_COUNT = 50
    const val MAX_STORAGE_BYTES = 256L * 1024 * 1024
}

internal fun nextMonotonicSnapshotId(nowMillis: Long, latestPersistedId: Long?): Long {
    val minimumNextId = latestPersistedId?.let { previousId ->
        require(previousId < Long.MAX_VALUE) { "Snapshot ID space exhausted" }
        previousId + 1L
    }
    return minimumNextId?.let { maxOf(nowMillis, it) } ?: nowMillis
}

internal class AutomaticSnapshotLimiter(
    private val minimumIntervalMillis: Long = AutomaticSnapshotPolicy.MIN_INTERVAL_MILLIS,
    private val elapsedRealtime: () -> Long = { SystemClock.elapsedRealtime() },
) {
    init {
        require(minimumIntervalMillis >= 0)
    }

    private var lastAcceptedAt: Long? = null

    @Synchronized
    fun tryAcquire(): Boolean {
        val now = elapsedRealtime()
        val previous = lastAcceptedAt
        if (previous != null && now - previous < minimumIntervalMillis) return false
        lastAcceptedAt = now
        return true
    }
}
