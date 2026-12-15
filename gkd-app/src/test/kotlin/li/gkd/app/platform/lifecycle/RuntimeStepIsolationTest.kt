package li.gkd.app.platform.lifecycle

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeStepIsolationTest {
    @Test
    fun errorsAndExceptionsAreIsolatedSoLaterStepsStillRun(): Unit = runBlocking {
        val failures = mutableListOf<Throwable>()
        val ran = mutableListOf<String>()
        runIsolatedStep({ throw NoSuchMethodError("hidden api missing") }) { failures += it }
        runIsolatedStep({ throw IllegalStateException("no resolvable home") }) { failures += it }
        runIsolatedStep({ ran += "next" }) { failures += it }

        assertEquals(
            listOf(NoSuchMethodError::class, IllegalStateException::class),
            failures.map { it::class },
        )
        assertEquals(listOf("next"), ran)
    }

    @Test
    fun cancellationLeakedFromAStepOwnTimeoutIsOnlyAFailure(): Unit = runBlocking {
        val failures = mutableListOf<Throwable>()
        runIsolatedStep({ withTimeout(1) { delay(10_000) } }) { failures += it }
        val reachedNextStep = true

        assertTrue(failures.single() is TimeoutCancellationException)
        assertTrue(reachedNextStep)
    }

    @Test
    fun realCancellationOfTheSynchronizerStillPropagates(): Unit = runBlocking {
        val failures = mutableListOf<Throwable>()
        var reachedNextStep = false
        val job = launch {
            runIsolatedStep({ awaitCancellation() }) { failures += it }
            reachedNextStep = true
        }
        yield()
        job.cancelAndJoin()

        assertTrue(job.isCancelled)
        assertTrue(failures.isEmpty())
        assertFalse(reachedNextStep)
    }
}
