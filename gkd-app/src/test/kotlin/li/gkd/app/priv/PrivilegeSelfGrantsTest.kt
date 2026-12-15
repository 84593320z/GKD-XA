package li.gkd.app.priv

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivilegeSelfGrantsTest {
    @Test
    fun expectedRestrictionsStayQuietWhenRequiredPermissionIsGranted() {
        val grants = PrivilegeSelfGrants { true }
        assertTrue(grants.refresh(restricted = true) { error("restricted grant must be skipped") }.isEmpty())
    }

    @Test
    fun restrictedServerCannotEraseAMissingRequiredPermission() {
        val grants = PrivilegeSelfGrants { false }
        assertEquals(listOf("WRITE_SECURE_SETTINGS:Missing"), grants.refresh(true) { emptyList() })
        val feedback = PrivilegeGrantFeedback()
        assertEquals(PrivilegeGrantNotice.Partial, feedback.next(true, grants.failures, true))
    }

    @Test
    fun successfulFallbackClearsOnlyItsOwnEarlierFailure() = runBlocking {
        var granted = false
        val grants = PrivilegeSelfGrants { granted }
        grants.refresh(false) { listOf("SYSTEM_ALERT_WINDOW") }
        grants.ensureWrite(root = false) { granted = true; 0 }
        assertEquals(listOf("SYSTEM_ALERT_WINDOW"), grants.failures)
    }

    @Test
    fun rootFailureIsSanitizedAndSurvivesRestrictedRefresh() = runBlocking {
        val grants = PrivilegeSelfGrants { false }
        grants.ensureWrite(root = true) { error("secret token shell stderr") }
        assertEquals(listOf("WRITE_SECURE_SETTINGS:Root"), grants.failures)
        assertEquals(grants.failures, grants.refresh(true) { emptyList() })
        assertFalse(grants.failures.joinToString().contains("secret"))
        assertEquals(PrivilegeGrantNotice.Partial, PrivilegeGrantFeedback().next(true, grants.failures, true))
    }

    @Test
    fun nonzeroPmExitProducesPartialAndDoesNotRerunOnEverySync() = runBlocking {
        var commands = 0
        val grants = PrivilegeSelfGrants { false }
        grants.ensureWrite(root = false) { commands++; 1 }
        repeat(3) {
            grants.refresh(true) { emptyList() }
            grants.ensureWrite(root = false) { commands++; 0 }
        }
        assertEquals(1, commands)
        assertEquals(listOf("WRITE_SECURE_SETTINGS:ShellExit"), grants.failures)
        assertEquals(PrivilegeGrantNotice.Partial, PrivilegeGrantFeedback().next(true, grants.failures, true))
    }

    @Test
    fun commandStartExceptionProducesControlledFailure() = runBlocking {
        val grants = PrivilegeSelfGrants { false }
        grants.ensureWrite(root = false) { error("/private/path stderr") }
        assertEquals(listOf("WRITE_SECURE_SETTINGS:Shell"), grants.failures)
    }

    @Test
    fun timeoutProducesPartialInsteadOfConnectionSuccess() = runBlocking {
        val grants = PrivilegeSelfGrants { false }
        grants.ensureWrite(root = false, timeoutMillis = 1L) { awaitCancellation() }
        assertEquals(listOf("WRITE_SECURE_SETTINGS:Timeout"), grants.failures)
        assertEquals(PrivilegeGrantNotice.Partial, PrivilegeGrantFeedback().next(true, grants.failures, true))
    }

    @Test
    fun zeroExitOrSkippedRootGrantStillRequiresSystemVerification() = runBlocking {
        for (root in listOf(false, true)) {
            val grants = PrivilegeSelfGrants { false }
            grants.ensureWrite(root) { 0 }
            assertEquals(listOf("WRITE_SECURE_SETTINGS:Missing"), grants.failures)
        }
    }

    @Test
    fun externalPermissionGrantClearsFailureEvenAfterFallbackWasConsumed() = runBlocking {
        var granted = false
        var commands = 0
        val grants = PrivilegeSelfGrants { granted }
        grants.ensureWrite(false) { commands++; 1 }
        granted = true
        grants.refresh(true) { emptyList() }
        grants.ensureWrite(false) { commands++; 0 }
        assertEquals(1, commands)
        assertTrue(grants.failures.isEmpty())
        assertEquals(PrivilegeGrantNotice.Connected, PrivilegeGrantFeedback().next(true, grants.failures, true))
    }

    @Test
    fun permissionCheckFailureCannotProduceSuccess() {
        val grants = PrivilegeSelfGrants { error("sensitive check details") }
        assertEquals(listOf("WRITE_SECURE_SETTINGS:Check"), grants.refresh(true) { emptyList() })
    }

    @Test
    fun callerCancellationIsPropagatedAndDoesNotBecomeShellFailure() = runBlocking {
        val grants = PrivilegeSelfGrants { false }
        val job = async(start = CoroutineStart.UNDISPATCHED) {
            grants.ensureWrite(root = false) { awaitCancellation() }
        }
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals(listOf("WRITE_SECURE_SETTINGS:Missing"), grants.failures)
    }
}
