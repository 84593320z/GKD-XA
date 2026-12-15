package li.gkd.app.util

import li.gkd.app.text.UiStrings
import li.gkd.app.ui.share.safeUiErrorMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class UpdateCheckErrorMessageTest {
    @Test
    fun manualUpdateCheckFailureMessageDoesNotExposeExceptionMessageOrStack() {
        val secret = "credential-bearing-failure-detail"
        val error = IllegalStateException(secret)

        val message = safeUiErrorMessage(error)

        assertEquals(UiStrings.exception_unknown, message)
        assertFalse(message.contains(secret))
        assertFalse(message.contains(error.stackTraceToString()))
    }

    @Test
    fun backupFailureMessageDoesNotExposeExceptionMessageOrStack() {
        val secret = listOf("backup", "failure", "private", "detail").joinToString("-")
        val backupError = IllegalStateException(secret)
        val message = safeUiErrorMessage(backupError)

        assertEquals(UiStrings.exception_unknown, message)
        assertFalse(message.contains(secret))
        assertFalse(message.contains(backupError.stackTraceToString()))
    }
}
