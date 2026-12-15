package priv.kit.ui

import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import priv.kit.ui.adb.pairing.PrivilegeUiPairingSession

class PrivilegePairingDeadlineTest {
    private val notification = PairingNotificationSession("owner", "session-1", 1_000L)

    @Test
    fun repeatedSameOwnerStartKeepsOriginalSessionDeadline() {
        val firstAttach = 1_000L
        assertEquals(600_000L, remainingPairingSessionMillis(firstAttach, firstAttach, 600_000L))
        assertEquals(420_000L, remainingPairingSessionMillis(firstAttach, firstAttach + 180_000L, 600_000L))
        assertEquals(0L, remainingPairingSessionMillis(firstAttach, firstAttach + 600_000L, 600_000L))
        assertEquals(600_000L, remainingPairingSessionMillis(firstAttach, firstAttach - 100L, 600_000L))
    }

    @Test
    fun deepSleepExpiresInputAndContinuationBeforeTheUptimeCallbackRuns() {
        assertEquals(PairingCommandDecision.ALLOW, notification.check(600_999, false, requiresInput = true))
        for (now in listOf(601_000L, 900_000L)) {
            assertEquals(PairingCommandDecision.EXPIRE, notification.check(now, false, requiresInput = true))
            assertEquals(PairingCommandDecision.EXPIRE, notification.check(now, false, acceptsInput = false))
        }
    }

    @Test
    fun busyNotificationRejectsKeypadAndRemoteInputButAllowsExplicitStop() {
        assertEquals(
            PairingCommandDecision.IGNORE,
            notification.check(2_000, false, requiresInput = true, acceptsInput = false),
        )
        assertEquals(PairingCommandDecision.ALLOW, notification.check(2_000, false, acceptsInput = false))
        // A completed RemoteInput may still have a visible stop action during the dismissal grace.
        assertEquals(PairingCommandDecision.IGNORE, notification.check(2_000, stopping = true))
        assertEquals(PairingCommandDecision.IGNORE, notification.check(601_000, stopping = true))
    }

    @Test
    fun staleOrUnboundActionsCannotSubmitEditOrStopAReplacement() {
        for (input in listOf(true, false)) {
            for ((owner, uri) in listOf(
                "other" to "session-1", "owner" to "old-session", null to "session-1", "owner" to null,
            )) {
                assertEquals(PairingCommandDecision.IGNORE, notification.check(2_000, false, owner, uri, input))
            }
        }
    }

    @Test
    fun controllerOnlyAcceptsInputInActiveNonSubmittingStates() {
        val session = PrivilegeUiPairingSession({ null }, { 1_000L })
        assertFalse(session.acceptsInput(PrivilegeUiAdbPairingStatus.FOUND))
        session.begin(null)
        val accepting = setOf(
            PrivilegeUiAdbPairingStatus.SEARCHING,
            PrivilegeUiAdbPairingStatus.FOUND,
            PrivilegeUiAdbPairingStatus.FAILED,
        )
        for (status in PrivilegeUiAdbPairingStatus.entries) {
            assertEquals(status.name, status in accepting, session.acceptsInput(status))
        }
        checkNotNull(session.trySubmit())
        for (status in PrivilegeUiAdbPairingStatus.entries) assertFalse(session.acceptsInput(status))
    }

    @Test
    fun lateCancellationLeavesTheCompletingCoroutineAlone() {
        val session = PrivilegeUiPairingSession({ null }, { 1_000L })
        session.begin(null)
        val first = checkNotNull(session.trySubmit())
        val completingJob = Job()
        session.attach(first, completingJob)
        session.finishOperation()
        session.invalidate()
        assertTrue(completingJob.isActive)
        assertFalse(session.isCurrent(first))
        assertNull(session.trySubmit())
        completingJob.complete()
    }

    @Test
    fun secondSubmitCannotCancelFirstAndAnOldFailureCannotUnlockItsSuccessor() {
        val session = PrivilegeUiPairingSession({ null }, { 1_000L })
        val discovery = Job()
        session.attach(session.begin(null), discovery)
        val first = checkNotNull(session.trySubmit())
        val firstJob = Job()
        session.attach(first, firstJob)
        assertTrue(discovery.isCancelled)
        assertNull(session.trySubmit())
        assertTrue(firstJob.isActive)
        assertTrue(session.isCurrent(first))
        session.submissionFailed(first)
        val retry = checkNotNull(session.trySubmit())
        val retryJob = Job()
        session.attach(retry, retryJob)
        session.submissionFailed(first)
        assertNull(session.trySubmit())
        assertTrue(retryJob.isActive)
        session.invalidate()
        assertTrue(retryJob.isCancelled)
        assertFalse(session.isCurrent(retry))
        assertNull(session.trySubmit())
    }

    @Test
    fun cancellationBeforeAttachCannotReviveAStaleSubmission() {
        val session = PrivilegeUiPairingSession({ null }, { 1_000L })
        session.begin(null)
        val first = checkNotNull(session.trySubmit())
        session.invalidate()
        val replacement = session.begin(null)
        val lateJob = Job()
        session.attach(first, lateJob)
        assertTrue(lateJob.isCancelled)
        assertTrue(session.isCurrent(replacement))
    }

    @Test
    fun controllerDeadlineSurvivesDiscoveryRestartRetryAndDeepSleep() {
        var now = 1_000L
        val session = PrivilegeUiPairingSession({ null }, { now })
        session.begin(null)
        now = 180_000L
        session.begin(null)
        now = 600_999L
        val first = checkNotNull(session.trySubmit())
        assertFalse(session.expired)
        now = 601_000L
        assertTrue(session.expired)
        session.submissionFailed(first)
        assertNull(session.trySubmit())
        session.invalidate()
        session.begin(null)
        assertFalse(session.expired)
    }

    @Test
    fun newerQueuedStartSupersedesRemoteInputGraceStopBeforeCallback() {
        val commands = PairingCommandGeneration()
        val firstStart = commands.accept()
        val delayedStop = commands.accept()

        // RemoteInput has completed, but its 500 ms notification-dismiss callback has not fired.
        val replacementStart = commands.accept()
        assertFalse(commands.mayStop(delayedStop, "first-owner", "replacement-owner"))
        assertFalse(commands.isCurrent(firstStart))
        assertTrue(commands.isCurrent(replacementStart))
        assertTrue(commands.mayStop(replacementStart, "replacement-owner", "replacement-owner"))
    }

    @Test
    fun startSupersededDuringDeliveryGetsRejectedAndCannotStopDeliveredReplacement() {
        val commands = PairingCommandGeneration()
        val queuedStart = commands.accept()
        val replacementStart = commands.accept()

        // Models onStartCommand delivery of the old request after startWithText accepted the new one.
        assertFalse(commands.isCurrent(queuedStart))
        assertNull(commands.startIdForStop(queuedStart, "owner", "owner", latestDeliveredStartId = 8))
        assertTrue(commands.isCurrent(replacementStart))
        assertEquals(9, commands.startIdForStop(replacementStart, "owner", "owner", latestDeliveredStartId = 9))
        assertNull(commands.startIdForStop(replacementStart, "owner", "other-owner", latestDeliveredStartId = 9))
    }
}
