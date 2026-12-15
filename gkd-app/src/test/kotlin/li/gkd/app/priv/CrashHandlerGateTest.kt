package li.gkd.app.priv

import li.gkd.app.delegateUncaughtException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CrashHandlerGateTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun secondaryExceptionCannotKillBeforePrimaryWriterPersists() {
        val gate = CrashHandlerGate(writerTimeoutMillis = 3_500)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val persisted = CountDownLatch(1)
        val writes = AtomicInteger()
        val kills = AtomicInteger()
        val state = temporary.root.resolve("crash.state")
        val primary = Thread {
            gate.handle(
                writeCrash = {
                    started.countDown()
                    release.await()
                    writes.incrementAndGet()
                    PersistedCrashWindow(state, threshold = 2).recordCrash(1_000)
                    persisted.countDown()
                },
                terminate = { kills.incrementAndGet() },
            )
        }
        val secondary = Thread {
            gate.handle(
                writeCrash = { writes.incrementAndGet() },
                terminate = { kills.incrementAndGet() },
            )
        }
        try {
            primary.start()
            assertTrue(started.await(1, TimeUnit.SECONDS))
            secondary.start()
            secondary.join(1_000)
            assertFalse(secondary.isAlive)
            assertEquals(0, kills.get())
            assertFalse(state.exists())
            release.countDown()
            primary.join(2_000)
            assertFalse(primary.isAlive)
            assertEquals(0L, persisted.count)
            assertEquals(1, writes.get())
            assertEquals(1, kills.get())
            // The first persisted crash survives recreating the process-owned window.
            assertFalse(PersistedCrashWindow(state, threshold = 2).isBlocked)
            assertTrue(PersistedCrashWindow(state, threshold = 2).recordCrash(2_000))
        } finally {
            release.countDown()
            primary.join(4_000)
            if (secondary.state != Thread.State.NEW) secondary.join(1_000)
        }
    }

    @Test fun stuckWriterStillEndsAtPrimaryDeadline() {
        val gate = CrashHandlerGate(writerTimeoutMillis = 100)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writerDone = CountDownLatch(1)
        val kills = AtomicInteger()
        val primary = Thread {
            gate.handle(
                writeCrash = {
                    started.countDown()
                    try { release.await() } finally { writerDone.countDown() }
                },
                terminate = { kills.incrementAndGet() },
            )
        }
        try {
            primary.start()
            assertTrue(started.await(1, TimeUnit.SECONDS))
            primary.join(2_000)
            assertFalse("Primary handler exceeded bounded writer wait", primary.isAlive)
            assertEquals(1, kills.get())
            assertEquals(1L, writerDone.count)
        } finally {
            release.countDown()
            primary.join(2_000)
            assertTrue(writerDone.await(1, TimeUnit.SECONDS))
        }
    }

    @Test fun interruptedPrimaryDoesNotSkipPersistence() {
        val gate = CrashHandlerGate(writerTimeoutMillis = 3_500)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writes = AtomicInteger()
        val kills = AtomicInteger()
        val interruptRestored = AtomicBoolean()
        val primary = Thread {
            gate.handle(
                writeCrash = {
                    started.countDown()
                    release.await()
                    writes.incrementAndGet()
                },
                terminate = {
                    interruptRestored.set(Thread.currentThread().isInterrupted)
                    kills.incrementAndGet()
                },
            )
        }
        try {
            primary.start()
            assertTrue(started.await(1, TimeUnit.SECONDS))
            primary.interrupt()
            // A reentrant/secondary handler must not steal writer or kill ownership either.
            gate.handle({ writes.incrementAndGet() }, { kills.incrementAndGet() })
            assertEquals(0, kills.get())
            release.countDown()
            primary.join(2_000)
            assertFalse(primary.isAlive)
            assertEquals(1, writes.get())
            assertEquals(1, kills.get())
            assertTrue(interruptRestored.get())
        } finally {
            release.countDown()
            primary.join(4_000)
        }
    }

    @Test fun failedCrashPersistenceStillDelegatesOriginalCrashOnce() {
        val gate = CrashHandlerGate(writerTimeoutMillis = 1_000)
        val crashingThread = Thread.currentThread()
        val crash = IllegalStateException("original crash")
        val persistenceFailure = IllegalStateException("structured crash persistence failed")
        val writerFailure = AtomicReference<Throwable?>()
        val delegations = AtomicInteger()
        val fallbacks = AtomicInteger()
        val receivedThread = AtomicReference<Thread?>()
        val receivedError = AtomicReference<Throwable?>()
        val previousHandler = Thread.UncaughtExceptionHandler { thread, error ->
            delegations.incrementAndGet()
            receivedThread.set(thread)
            receivedError.set(error)
        }
        val originalDefaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            if (thread.name == "gkd-crash-writer") {
                writerFailure.set(error)
            } else {
                originalDefaultHandler?.uncaughtException(thread, error)
            }
        }

        try {
            gate.handle(
                writeCrash = { throw persistenceFailure },
                terminate = {
                    delegateUncaughtException(previousHandler, crashingThread, crash) {
                        fallbacks.incrementAndGet()
                    }
                },
            )
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(originalDefaultHandler)
        }

        assertSame(persistenceFailure, writerFailure.get())
        assertEquals(1, delegations.get())
        assertSame(crashingThread, receivedThread.get())
        assertSame(crash, receivedError.get())
        assertEquals(1, fallbacks.get())
    }

    @Test fun returningPreviousHandlerDelegatesOnceAndRunsFallbackOnce() {
        val crashingThread = Thread.currentThread()
        val crash = IllegalStateException("original crash")
        val delegations = AtomicInteger()
        val fallbacks = AtomicInteger()
        val receivedThread = AtomicReference<Thread?>()
        val receivedError = AtomicReference<Throwable?>()
        val sequence = mutableListOf<String>()
        val previousHandler = Thread.UncaughtExceptionHandler { thread, error ->
            delegations.incrementAndGet()
            receivedThread.set(thread)
            receivedError.set(error)
            sequence += "delegate"
        }

        delegateUncaughtException(previousHandler, crashingThread, crash) {
            fallbacks.incrementAndGet()
            sequence += "fallback"
        }

        assertEquals(1, delegations.get())
        assertSame(crashingThread, receivedThread.get())
        assertSame(crash, receivedError.get())
        assertEquals(1, fallbacks.get())
        assertEquals(listOf("delegate", "fallback"), sequence)
    }

    @Test fun throwingPreviousHandlerStillRunsFallback() {
        val crashingThread = Thread.currentThread()
        val crash = IllegalStateException("original crash")
        val delegateFailure = IllegalArgumentException("previous handler failed")
        val delegations = AtomicInteger()
        val fallbacks = AtomicInteger()
        val receivedThread = AtomicReference<Thread?>()
        val receivedError = AtomicReference<Throwable?>()
        val sequence = mutableListOf<String>()
        val previousHandler = Thread.UncaughtExceptionHandler { thread, error ->
            delegations.incrementAndGet()
            receivedThread.set(thread)
            receivedError.set(error)
            sequence += "delegate"
            throw delegateFailure
        }
        var thrown: Throwable? = null

        try {
            delegateUncaughtException(previousHandler, crashingThread, crash) {
                fallbacks.incrementAndGet()
                sequence += "fallback"
            }
        } catch (error: Throwable) {
            thrown = error
        }

        assertSame(delegateFailure, thrown)
        assertEquals(1, delegations.get())
        assertSame(crashingThread, receivedThread.get())
        assertSame(crash, receivedError.get())
        assertEquals(1, fallbacks.get())
        assertEquals(listOf("delegate", "fallback"), sequence)
    }

    @Test fun missingPreviousHandlerUsesProcessKillFallback() {
        val fallbacks = AtomicInteger()

        delegateUncaughtException(null, Thread.currentThread(), IllegalStateException("crash")) {
            fallbacks.incrementAndGet()
        }

        assertEquals(1, fallbacks.get())
    }
}
