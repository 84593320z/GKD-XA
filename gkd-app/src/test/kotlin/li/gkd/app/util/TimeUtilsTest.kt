package li.gkd.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class TimeUtilsTest {
    @Test
    fun dateFormattingIsStableUnderConcurrentUse() {
        val pattern = "yyyy-MM-dd HH:mm:ss"
        val timestamps = (0L until 64L).map { it * 86_400_000L }
        val expectedFormatter = DateTimeFormatter.ofPattern(pattern).withZone(ZoneId.systemDefault())
        val executor = Executors.newFixedThreadPool(8)
        try {
            val futures = executor.invokeAll(timestamps.map { timestamp ->
                Callable { TimeUtils.formatDate(timestamp, pattern) }
            })
            val actual = futures.map { it.get() }
            val expected = timestamps.map { expectedFormatter.format(Instant.ofEpochMilli(it)) }
            assertEquals(expected, actual)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun throttleTimerUsesInjectedElapsedRealtimeClock() {
        var elapsed = 10_000L
        val timer = ThrottleTimer(interval = 500L, elapsedRealtime = { elapsed })

        assertTrue(timer.expired())
        elapsed = 10_500L
        assertFalse(timer.expired())
        elapsed = 10_501L
        assertTrue(timer.expired())
    }
}
