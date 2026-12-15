package li.gkd.app.a11y

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import li.gkd.app.data.ActionResult
import li.gkd.app.data.RpcError
import li.gkd.app.data.RuleStatus
import li.gkd.app.data.performPositionAction
import li.gkd.app.domain.rule.awaitSubmittedAction
import li.gkd.app.service.AutomatorServiceHandoff
import li.gkd.app.text.UiStrings
import org.junit.Assert.*
import org.junit.Test

class ActionAdmissionTest {
    private val pageLock = Any()
    private val handoff = AutomatorServiceHandoff<Any>()
    private val service = Any()
    private val lease = checkNotNull(handoff.accept(service, null) { true })
    private val originalPage = TopActivity("app", "page")
    private var page = originalPage
    private var allowed = true
    private val point = 10f to 20f

    private fun gate(
        isRuleEligible: () -> Boolean = { true },
        beforeLock: () -> Unit = {},
    ) = ActionAdmission(
        gestureService = null,
        page = originalPage,
        lease = lease,
        currentPage = { page },
        currentLease = { handoff.current },
        canSubmit = { allowed },
        isRuleEligible = isRuleEligible,
        underLocks = { block ->
            beforeLock()
            synchronized(pageLock) { synchronized(handoff, block) }
        },
    )

    private suspend fun rejected(block: suspend () -> Unit) {
        try {
            block()
            fail("Expected a stale action to be rejected")
        } catch (_: ActionRejected) {
            // A rejected attempt is not a normal false result that permits fallback.
        }
    }

    @Test
    fun ruleExpiryCannotMaskAStalePageLeaseOrQueryAtAdmission() = runBlocking {
        val rule = resolvedTestRules("[{matches:'*',matchTime:10}]").single()
        rule.resetState(1_000L)
        suspend fun assertAborted() = rejected {
            val admission = gate(isRuleEligible = { rule.statusAt(1_011L) == RuleStatus.StatusOk })
            performRuleAction(rule, isCurrent = { true }, now = { 1_010L }) {
                admission.performChecked { error("stale query must not dispatch") }
            }
        }
        allowed = false
        assertAborted()
        allowed = true
        page = originalPage.copy()
        assertAborted()
        page = originalPage
        handoff.disconnect(service) { true }
        assertAborted()
    }

    @Test
    fun ruleExpiryAfterFailedSubmissionStillAbortsBeforeFallback() = runBlocking {
        val rule = resolvedTestRules("[{matches:'*',matchTime:10,actionMaximum:1}]").single()
        rule.resetState(1_000L)
        for (blocking in listOf(false, true)) {
            var now = 1_010L
            var calls = 0
            val admission = gate(isRuleEligible = { rule.statusAt(now) == RuleStatus.StatusOk })
            rejected {
                performRuleAction(rule, isCurrent = { true }, now = { now }) {
                    admission.performChecked {
                        val first = { calls++; now++; false }
                        if (blocking) {
                            performPositionAction("clickCenter", point, first) { error("stale gesture fallback") }
                        } else {
                            val current = currentActionAdmission()
                            assertFalse(current.submit(first))
                            ActionResult("clickCenter", current.submitBlocking { error("stale blocking fallback") })
                        }
                    }
                }
            }
            assertEquals(1, calls)
            assertEquals(RuleStatus.Status4, rule.statusAt(now))
        }
    }

    @Test
    fun replacingAnEqualPageWhileWaitingForAdmissionStopsSubmission() = runBlocking {
        val waiting = CountDownLatch(1)
        val admission = gate { waiting.countDown() }
        val action = synchronized(pageLock) {
            async(Dispatchers.Default) {
                rejected { admission.submit { error("dispatched on replacement page") } }
            }.also {
                assertTrue(waiting.await(5, TimeUnit.SECONDS))
                page = originalPage.copy()
            }
        }
        action.await()
    }

    @Test
    fun gestureSubmissionHoldsBothLocksButWaitingForCompletionDoesNot() = runBlocking {
        val admission = gate()
        lateinit var finish: (Boolean) -> Unit
        val action = async(start = CoroutineStart.UNDISPATCHED) {
            awaitSubmittedAction(5_000) { callback ->
                admission.submit {
                    assertTrue(Thread.holdsLock(pageLock))
                    assertTrue(Thread.holdsLock(handoff))
                    finish = callback
                    true
                }
            }
        }
        assertFalse(action.isCompleted)
        assertFalse(Thread.holdsLock(pageLock))
        assertFalse(Thread.holdsLock(handoff))
        synchronized(pageLock) { page = originalPage.copy() }
        finish(true)
        assertTrue(action.await())
        rejected { admission.checkCurrent() }
    }

    @Test
    fun restoringTheSameServiceDoesNotRestoreItsOldLease() = runBlocking {
        val admission = gate()
        val replacement = Any()
        assertNotNull(handoff.accept(replacement, service) { true })
        assertSame(service, handoff.disconnect(replacement) { true }?.service)
        rejected { admission.submitBlocking { error("old service lease") } }
        rejected { admission.submit { error("old service lease") } }
    }

    @Test
    fun cancellationWhileAcquiringLocksPreventsDispatch() = runBlocking {
        val waiting = CountDownLatch(1)
        val admission = gate { waiting.countDown() }
        var dispatched = false
        val action = synchronized(pageLock) {
            async(Dispatchers.Default) {
                admission.submit { dispatched = true; true }
            }.also {
                assertTrue(waiting.await(5, TimeUnit.SECONDS))
                it.cancel()
            }
        }
        action.cancelAndJoin()
        assertFalse(dispatched)
    }

    @Test
    fun blockingSuccessIsNotReplayedAndDoesNotHoldPageOrHandoffLocks() = runBlocking {
        withContext(gate()) {
            val result = performPositionAction("swipe", point, {
                assertFalse(Thread.holdsLock(pageLock))
                assertFalse(Thread.holdsLock(handoff))
                page = originalPage.copy()
                true
            }) { error("successful action replayed") }
            assertEquals(ActionResult("swipe", true, shell = true, position = point), result)
        }
    }

    @Test
    fun failedCommandOnStalePageNeverPreparesGesture() = runBlocking {
        withContext(gate()) {
            rejected {
                performPositionAction("clickCenter", point, { page = originalPage.copy(); false }) {
                    error("gesture fallback on a stale page")
                }
            }
        }
    }

    @Test
    fun fallbackRechecksWindowAfterPreparationAndOnlyDispatchesWhileCurrent() = runBlocking {
        withContext(gate()) {
            var calls = 0
            suspend fun attempt(changeWindow: Boolean) = performPositionAction("longClickCenter", point, { false }) {
                if (changeWindow) allowed = false
                currentActionAdmission().submit { calls++; true }
            }
            assertEquals(ActionResult("longClickCenter", true, position = point), attempt(false))
            rejected { attempt(true) }
            assertEquals(1, calls)
        }
    }

    @Test
    fun rpcMapsOnlyRejectionAndNeverReusesAnAbsentAdmission() = runBlocking {
        rejected { currentActionAdmission() }
        val admission = gate()
        val error = runCatching {
            performRpcAction(admission) {
                assertSame(admission, currentActionAdmission())
                allowed = false
                ActionResult("back", currentActionAdmission().submit { error("stale RPC") })
            }
        }.exceptionOrNull()
        assertTrue(error is RpcError)
        assertEquals(UiStrings.screen_nodes_unavailable, error?.message)
        allowed = true
        val cancellation = CancellationException("caller cancelled")
        val propagated = runCatching { performRpcAction(admission) { throw cancellation } }.exceptionOrNull()
        // Coroutine stack-trace recovery may copy the exception across withContext.
        assertTrue(propagated is CancellationException)
        assertEquals(cancellation.message, propagated?.message)
        assertTrue(generateSequence(propagated) { it.cause }.any { it === cancellation })
        rejected { currentActionAdmission() }
    }
}
