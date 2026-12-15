package li.gkd.app.domain.rule

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class BoundedBlockingRunnerTest {
    @Test
    fun timedOutUninterruptibleCallsKeepTheirSlotsAndLateValuesAreDiscarded() = runBlocking {
        val runner = BoundedBlockingRunner(2, "binder-test")
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val discarded = CountDownLatch(2)
        val startedCount = AtomicInteger()
        val rejectedCount = AtomicInteger()
        try {
            val requests = (1..2).map {
                async(start = CoroutineStart.UNDISPATCHED) {
                    runner.runOutcome(100, onDiscard = { _: Int -> discarded.countDown() }) {
                        startedCount.incrementAndGet()
                        entered.countDown()
                        // Model a blocking platform call by intentionally ignoring interruption.
                        while (true) {
                            try { release.await(); break } catch (_: InterruptedException) { }
                        }
                        42
                    }
                }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            requests.forEach { assertEquals(BoundedBlockingOutcome.TimedOut, it.await()) }
            repeat(100) {
                assertSame(BoundedBlockingOutcome.Busy, runner.runOutcome(1_000, onNotStarted = { rejectedCount.incrementAndGet() }) {
                    startedCount.incrementAndGet(); 7
                })
            }
            assertEquals(2, startedCount.get())
            assertEquals(100, rejectedCount.get())
            release.countDown()
            assertTrue(discarded.await(2, TimeUnit.SECONDS))
        } finally { release.countDown(); runner.close() }
    }

    @Test
    fun cancellingTheCallerDiscardsLateValueWithoutFreeingTheWorkerEarly() = runBlocking {
        val runner = BoundedBlockingRunner(1, "cancel-test")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val discarded = CountDownLatch(1)
        try {
            val request = async(start = CoroutineStart.UNDISPATCHED) {
                runner.runOutcome(5_000, onDiscard = { _: Int -> discarded.countDown() }) {
                    entered.countDown(); release.await(); 1
                }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            request.cancelAndJoin()
            assertTrue(request.isCancelled)
            var unexpectedlyStarted = false
            assertSame(BoundedBlockingOutcome.Busy, runner.runOutcome(1_000) { unexpectedlyStarted = true; 2 })
            assertFalse(unexpectedlyStarted)
            release.countDown()
            assertTrue(discarded.await(2, TimeUnit.SECONDS))
        } finally { release.countDown(); runner.close() }
    }

    @Test
    fun synchronousOutcomePreservesBusyTimeoutAndLateDiscard() {
        val runner = BoundedBlockingRunner(1, "sync-test")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val discarded = CountDownLatch(1)
        try {
            assertSame(BoundedBlockingOutcome.TimedOut, runner.callOutcome(30, onDiscard = { _: Int -> discarded.countDown() }) {
                entered.countDown(); release.await(); 1
            })
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertSame(BoundedBlockingOutcome.Busy, runner.callOutcome(30) { fail("busy call unexpectedly started"); 2 })
            assertNull(runner.call(30) { fail("compatibility call unexpectedly started"); 3 })
            release.countDown()
            assertTrue(discarded.await(2, TimeUnit.SECONDS))
        } finally { release.countDown(); runner.close() }
    }

    @Test
    fun busyIsExplicitAndOneRequeryRecoversWithoutQueueingWork() = runBlocking {
        val runner = BoundedBlockingRunner(1, "busy-retry-test")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val startedCount = AtomicInteger()
        val notStartedCount = AtomicInteger()
        try {
            val occupyingCall = async(start = CoroutineStart.UNDISPATCHED) {
                runner.runOutcome(2_000) {
                    startedCount.incrementAndGet()
                    entered.countDown()
                    release.await()
                    1
                }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val busy = runner.runOutcome(1_000, onNotStarted = { notStartedCount.incrementAndGet() }) {
                startedCount.incrementAndGet(); 2
            }
            assertSame(BoundedBlockingOutcome.Busy, busy)
            assertEquals(1, startedCount.get())
            assertEquals(1, notStartedCount.get())

            release.countDown()
            assertEquals(BoundedBlockingOutcome.Completed(1), occupyingCall.await())
            assertEquals(BoundedBlockingOutcome.Completed(3), runner.runOutcome(1_000) {
                startedCount.incrementAndGet(); 3
            })
            assertEquals(2, startedCount.get())
        } finally { release.countDown(); runner.close() }
    }

    @Test
    fun nullableRunCompatibilityAndCompletedNullArePreserved() = runBlocking {
        BoundedBlockingRunner(1, "success-test").use { runner ->
            assertEquals(BoundedBlockingOutcome.Completed(9), runner.runOutcome(1_000, onDiscard = { _: Int -> fail("successful value discarded") }) { 9 })
            assertEquals(8, runner.run(1_000) { 8 })
            assertEquals(BoundedBlockingOutcome.Completed<Int>(null), runner.runOutcome<Int>(1_000) { null })
            assertEquals(BoundedBlockingOutcome.Completed<Int>(null), runner.callOutcome(1_000) { null })
        }
        BoundedBlockingRunner(1, "failure-test").use { runner ->
            assertEquals(BoundedBlockingOutcome.Completed<Int>(null), runner.runOutcome<Int>(1_000) { throw IllegalStateException("platform failure") })
        }
    }
}
