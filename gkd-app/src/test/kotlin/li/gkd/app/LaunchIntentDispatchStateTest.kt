package li.gkd.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import li.gkd.app.text.UiStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchIntentDispatchStateTest {
    private val failDispatch: suspend (Exception) -> Unit = { throw it }

    @Test fun onlyFirstCreationSeedsTheOriginalIntent() = runTest {
        val initial = LaunchIntentDispatchState.restore(isRestored = false, originalLaunchIntent = "gkd://original")
        assertEquals(listOf("gkd://original"), initial.pendingIntents())
        initial.dispatchPending({ LaunchIntentDispatchOutcome.ACCEPTED }, failDispatch)

        val restored = LaunchIntentDispatchState.restore(isRestored = true, originalLaunchIntent = "gkd://original")
        assertTrue(restored.pendingIntents().isEmpty())
        restored.dispatchPending({ LaunchIntentDispatchOutcome.ACCEPTED }, failDispatch)
        assertTrue(restored.pendingIntents().isEmpty())
    }

    @Test fun acceptedAndUserCancelledIntentsAreConsumedOnce() = runTest {
        val state = LaunchIntentDispatchState(listOf("accepted", "cancelled"))
        val handled = mutableListOf<String>()
        state.dispatchPending({
            handled += it
            if (it == "cancelled") LaunchIntentDispatchOutcome.USER_CANCELLED
            else LaunchIntentDispatchOutcome.ACCEPTED
        }, failDispatch)

        assertEquals(listOf("accepted", "cancelled"), handled)
        assertTrue(state.pendingIntents().isEmpty())
        state.dispatchPending({ handled += it; LaunchIntentDispatchOutcome.ACCEPTED }, failDispatch)
        assertEquals(listOf("accepted", "cancelled"), handled)
    }

    @Test fun suspendedHandlerSerializesArrivalsAndSuppressesConcurrentDrain() = runTest {
        val state = LaunchIntentDispatchState(listOf("first"))
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val started = mutableListOf<String>()
        var activeHandlers = 0
        var maxActiveHandlers = 0

        val firstDrain = async {
            state.dispatchPending({ value ->
                activeHandlers++
                maxActiveHandlers = maxOf(maxActiveHandlers, activeHandlers)
                started += value
                try {
                    if (value == "first") {
                        firstStarted.complete(Unit)
                        releaseFirst.await()
                    }
                    LaunchIntentDispatchOutcome.ACCEPTED
                } finally {
                    activeHandlers--
                }
            }, failDispatch)
        }
        firstStarted.await()
        assertTrue(state.hasOutstandingRequests())
        assertTrue(state.enqueue("second"))
        state.dispatchPending({ started += it; LaunchIntentDispatchOutcome.ACCEPTED }, failDispatch)
        assertEquals(listOf("first"), started)

        releaseFirst.complete(Unit)
        firstDrain.await()
        assertEquals(listOf("first", "second"), started)
        assertEquals(1, maxActiveHandlers)
        assertFalse(state.hasOutstandingRequests())
    }

    @Test fun runtimeFailureIsReportedAndNeverAutomaticallyRetried() = runTest {
        val state = LaunchIntentDispatchState(listOf("partially-applied", "next"))
        val attempted = mutableListOf<String>()
        val failures = mutableListOf<String>()
        state.dispatchPending({
            attempted += it
            if (it == "partially-applied") error("import failed")
            LaunchIntentDispatchOutcome.ACCEPTED
        }, { failures += it.message.orEmpty() })

        assertEquals(listOf("partially-applied", "next"), attempted)
        assertEquals(listOf("import failed"), failures)
        assertTrue(state.pendingIntents().isEmpty())
        state.dispatchPending({ attempted += it; LaunchIntentDispatchOutcome.ACCEPTED }, failDispatch)
        assertEquals(listOf("partially-applied", "next"), attempted)
    }

    @Test fun deniedImportReportsOnceWithoutReplayingOrExposingThePath() = runTest {
        val state = LaunchIntentDispatchState(listOf("backup"))
        val messages = mutableListOf<String>()
        var attempts = 0
        repeat(2) {
            state.dispatchPending({
                attempts++
                throw java.io.IOException("import", java.nio.file.AccessDeniedException("/private/backup"))
            }, { messages += launchIntentFailureMessage(it) })
        }
        assertEquals(1, attempts)
        assertEquals(listOf(UiStrings.launch_intent_permission_denied), messages)
        assertFalse(messages.single().contains("/private"))
        assertEquals(UiStrings.launch_intent_failed, launchIntentFailureMessage(java.io.IOException("denied")))
    }

    @Test fun pendingQueueHasABoundedSize() = runTest {
        val state = LaunchIntentDispatchState<String>(maxPendingIntents = 1)
        assertTrue(state.enqueue("first"))
        assertFalse(state.enqueue("second"))
        assertEquals(listOf("first"), state.pendingIntents())
    }
}
