package li.gkd.app.priv

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PrivilegeContextRecoveryTest {
    @Test
    fun liveServerIsRetriedOnceWithoutAnotherServerEvent() = runBlocking {
        var binds = 0
        var pauses = 0
        val recovery = PrivilegeContextRecovery<String>({ 0L }, { pauses++ })
        val context = Any()
        val result = recovery.create("server", { true }, { true }, {
            if (++binds == 1) error("bind failed")
            context
        }, { fail("current context must not be discarded") })
        assertSame(context, result)
        assertEquals(2, binds)
        assertEquals(1, pauses)
        assertNull(recovery.failedServer.value)
    }

    @Test
    fun repeatedFailuresStopAndOnlyAnotherEventAfterCooldownCanRetry() = runBlocking {
        var now = 100L
        var binds = 0
        val recovery = PrivilegeContextRecovery<String>({ now }, {})
        suspend fun attempt(): Any? = recovery.create("server", { true }, { true }, {
            binds++
            error("initialize failed")
        }, {})
        try {
            attempt()
            fail("both failures must be reported")
        } catch (_: IllegalStateException) {
        }
        assertEquals(2, binds)
        assertEquals("server", recovery.failedServer.value)
        repeat(5) { assertNull(attempt()) }
        assertEquals(2, binds)
        now += 5_000L
        val context = Any()
        assertSame(context, recovery.create("server", { true }, { true }, {
            assertEquals("server", recovery.failedServer.value)
            binds++
            context
        }, {}))
        recovery.reset()
        assertNull(recovery.failedServer.value)
        assertEquals(3, binds)
    }

    private class Events {
        var now = 100L
        var server = "server"
        var desired = true
        var hasContext = false
        var binds = 0
        var waits = 0
        var succeed = false
        var beforeBind: suspend () -> Unit = {}
        var duringWait: suspend () -> Unit = {}
        val recovery = PrivilegeContextRecovery<String>({ now }, {})

        suspend fun dispatch(recovering: Boolean = true) {
            val owner = server
            recovery.dispatchUpdate(
                server = owner,
                recovering = recovering,
                isCurrent = { server == owner },
                canRecover = { desired },
                hasContext = { hasContext },
                wait = { millis ->
                    assertTrue(millis in 1L..5_000L)
                    waits++
                    duringWait()
                    now += millis
                },
            ) {
                try {
                    val context = recovery.create(owner, { server == owner }, { desired }, {
                        binds++
                        beforeBind()
                        if (!succeed) error("bind failed")
                        Any()
                    }, {})
                    if (context != null) {
                        hasContext = true
                        recovery.reset()
                    }
                } catch (error: IllegalStateException) {
                    // The production update reports a failed bind and returns normally as well.
                    if (error is CancellationException || error.message != "bind failed") throw error
                }
            }
        }
    }

    @Test
    fun failingRecoveryDoesNotScheduleAnotherAttemptForItsOwnFailure() = runBlocking {
        val events = Events()
        events.dispatch()
        assertEquals(2, events.binds)
        assertEquals(0, events.waits)
        events.dispatch(recovering = false)
        assertEquals(0, events.waits)
        events.dispatch()
        assertEquals(4, events.binds)
        assertEquals(1, events.waits)
    }

    @Test
    fun concurrentEventsQueuedBehindFailedBindShareOneCooldownAndOneRetry() = runBlocking {
        val events = Events()
        val finishBind = CompletableDeferred<Unit>()
        val releaseTimer = CompletableDeferred<Unit>()
        val timerStarted = CompletableDeferred<Unit>()
        events.beforeBind = { finishBind.await() }
        events.duringWait = { timerStarted.complete(Unit); releaseTimer.await() }
        val first = async(start = CoroutineStart.UNDISPATCHED) { events.dispatch() }
        val queued = List(5) { async(start = CoroutineStart.UNDISPATCHED) { events.dispatch() } }
        finishBind.complete(Unit)
        first.await()
        withTimeout(5_000L) { timerStarted.await() }
        // A new event during the timer must neither block on the bind lock nor start another timer.
        withTimeout(5_000L) { events.dispatch() }
        assertEquals(1, events.waits)
        assertEquals(2, events.binds)
        events.succeed = true
        releaseTimer.complete(Unit)
        queued.forEach { it.await() }
        assertTrue(events.hasContext)
        assertEquals(3, events.binds)
        assertEquals(1, events.waits)
        assertEquals(5_100L, events.now)
    }

    @Test
    fun queuedRetryRechecksServerUserIntentAndContextAfterDelay() = runBlocking {
        val changes = listOf<Events.() -> Unit>(
            { server = "new" }, { desired = false }, { hasContext = true },
        )
        for (change in changes) {
            val events = Events()
            events.dispatch()
            events.duringWait = { events.change() }
            events.dispatch()
            assertEquals(1, events.waits)
            assertEquals(2, events.binds)
        }
    }

    @Test
    fun cancellingTimerReleasesSlotForAnotherRecoveryEvent() = runBlocking {
        val events = Events()
        events.dispatch()
        events.duringWait = { awaitCancellation() }
        val timer = async(start = CoroutineStart.UNDISPATCHED) { events.dispatch() }
        timer.cancelAndJoin()
        events.duringWait = {}
        events.succeed = true
        events.dispatch()
        assertEquals(2, events.waits)
        assertEquals(3, events.binds)
        assertTrue(events.hasContext)
    }

    @Test
    fun replacingServerBypassesOldServersCooldown() = runBlocking {
        val recovery = PrivilegeContextRecovery<String>({ 0L }, {})
        try {
            recovery.create<Any>("old", { true }, { true }, { error("failed") }, {})
        } catch (_: IllegalStateException) {
        }
        val context = Any()
        assertSame(context, recovery.create("new", { true }, { true }, { context }, {}))
        assertNull(recovery.failedServer.value)
    }

    @Test
    fun serverDisappearingBeforeRetryDoesNotBindAgainOrPublishFailure() = runBlocking {
        var current = true
        var binds = 0
        val recovery = PrivilegeContextRecovery<String>({ 0L }, { current = false })
        assertNull(recovery.create<Any>("server", { current }, { true }, {
            binds++
            error("failed")
        }, {}))
        assertEquals(1, binds)
        assertNull(recovery.failedServer.value)
    }

    @Test
    fun supersededSuccessfulCreationIsDestroyedInsteadOfPublished() = runBlocking {
        var current = true
        val context = Any()
        var discarded: Any? = null
        val recovery = PrivilegeContextRecovery<String>({ 0L }, {})
        assertNull(recovery.create("server", { current }, { true }, {
            current = false
            context
        }, { discarded = it }))
        assertSame(context, discarded)
    }

    @Test
    fun bindTimeoutIsAFailureOfTheAttemptAndCanRecover() = runBlocking {
        var binds = 0
        val recovery = PrivilegeContextRecovery<String>({ 0L }, {})
        val context = Any()
        assertSame(context, recovery.create("server", { true }, { true }, {
            if (++binds == 1) withTimeout(1L) { awaitCancellation() }
            context
        }, {}))
        assertEquals(2, binds)
    }

    @Test
    fun userDisablingRecoveryPreventsTheSecondAttempt() = runBlocking {
        var binds = 0
        val recovery = PrivilegeContextRecovery<String>({ 0L }, {})
        try {
            recovery.create<Any>("server", { true }, { false }, { binds++; error("failed") }, {})
            fail("failure expected")
        } catch (_: IllegalStateException) {
        }
        assertEquals(1, binds)
    }

    @Test
    fun externalCancellationDuringBindDoesNotRetryOrRecordTerminalFailure() = runBlocking {
        var binds = 0
        var pauses = 0
        val recovery = PrivilegeContextRecovery<String>({ 0L }, { pauses++ })
        val job = async(start = CoroutineStart.UNDISPATCHED) {
            recovery.create<Any>("server", { true }, { true }, { binds++; awaitCancellation() }, {})
        }
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals(1, binds)
        assertEquals(0, pauses)
        assertNull(recovery.failedServer.value)
    }

    @Test
    fun cancellationDuringRetryDelayIsPropagated() = runBlocking {
        var binds = 0
        val recovery = PrivilegeContextRecovery<String>({ 0L }, { awaitCancellation() })
        val job = async(start = CoroutineStart.UNDISPATCHED) {
            recovery.create<Any>("server", { true }, { true }, { binds++; error("failed") }, {})
        }
        job.cancelAndJoin()
        assertEquals(1, binds)
        assertNull(recovery.failedServer.value)
    }

    @Test
    fun ordinaryCancellationIsNotConvertedToAFailedConnection() = runBlocking {
        var binds = 0
        val recovery = PrivilegeContextRecovery<String>({ 0L }, {})
        try {
            recovery.create<Any>("server", { true }, { true }, {
                binds++
                throw CancellationException("cancelled")
            }, {})
            fail("cancellation must propagate")
        } catch (_: CancellationException) {
        }
        assertEquals(1, binds)
        assertNull(recovery.failedServer.value)
    }
}
