package li.gkd.app.snapshot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomaticSnapshotPolicyTest {
    @Test
    fun snapshotIdsRemainIncreasingWhenWallClockMovesBackward() {
        assertEquals(500L, nextMonotonicSnapshotId(nowMillis = 500L, latestPersistedId = null))
        assertEquals(1_001L, nextMonotonicSnapshotId(nowMillis = 500L, latestPersistedId = 1_000L))
        assertEquals(1_002L, nextMonotonicSnapshotId(nowMillis = 1_002L, latestPersistedId = 1_001L))
        assertTrue(
            runCatching { nextMonotonicSnapshotId(nowMillis = 500L, latestPersistedId = Long.MAX_VALUE) }
                .isFailure,
        )
    }

    @Test
    fun limiterUsesMonotonicElapsedTimeAndEnforcesMinimumInterval() {
        var elapsed = 10_000L
        val limiter = AutomaticSnapshotLimiter(minimumIntervalMillis = 300L) { elapsed }

        assertTrue(limiter.tryAcquire())
        elapsed = 10_299L
        assertFalse(limiter.tryAcquire())
        elapsed = 10_300L
        assertTrue(limiter.tryAcquire())
    }
}
