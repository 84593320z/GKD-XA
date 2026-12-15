package li.gkd.app.ui.share

import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import li.gkd.app.data.subscription.SubscriptionHttpsUpgradeException
import li.gkd.app.data.subscription.sanitizeSubscriptionError
import li.gkd.app.text.UiStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SafeUiErrorMessageTest {
    @Test
    fun pageFallbackReplacesUntrustedDetailsButKeepsSpecificCauses() {
        val failure = IllegalStateException("database /private/path?key=secret")
        val fallback = UiStrings.data_load_failed
        assertEquals(fallback, safeUiErrorMessage(failure, fallback))
        assertEquals("", safeUiErrorMessage(failure, fallback = ""))
        assertEquals(fallback, safeUiErrorMessage(sanitizeSubscriptionError(failure), fallback))
        assertEquals(UiStrings.exception_permission_denied, safeUiErrorMessage(SecurityException(), fallback))
        assertEquals(UiStrings.exception_timeout, safeUiErrorMessage(SocketTimeoutException(), fallback))
    }

    @Test
    fun typedSubscriptionHintsSurviveGenericPageErrorHandling() {
        val fallback = UiStrings.subscription_load_failed
        val error = SubscriptionHttpsUpgradeException(UnknownHostException("private host"))
        val safe = sanitizeSubscriptionError(error)
        assertEquals(UiStrings.subscription_https_upgrade_failed(UiStrings.subscription_network_dns), safeUiErrorMessage(safe, fallback))
        assertEquals(fallback, safeUiErrorMessage(IllegalStateException(safe.message), fallback))
        assertEquals(UiStrings.subscription_missing_id(7L), safeUiErrorMessage(MissingSubscriptionException(7L), fallback))
    }

    @Test
    fun fileAccessDenialsArePermissionErrorsEvenInsideIoExceptions() {
        val path = "/private/backup.json"
        listOf(
            java.nio.file.AccessDeniedException(path),
            kotlin.io.AccessDeniedException(File(path)),
            SecurityException(path),
        ).forEach { denial ->
            val wrapped = IOException(path, denial)
            assertTrue(isUiPermissionFailure(wrapped))
            assertEquals(UiStrings.exception_permission_denied, safeUiErrorMessage(denial))
            assertEquals(UiStrings.exception_permission_denied, safeUiErrorMessage(wrapped))
            assertEquals("UI operation failed [permission]", safeUiErrorLogSummary(wrapped))
        }
        assertTrue(!isUiPermissionFailure(IOException("AccessDeniedException")))
    }

    @Test
    fun connectionFailuresAndDownloadDeadlineUseOwnedMessages() = runTest {
        listOf(ConnectException("private host"), NoRouteToHostException("private host")).forEach {
            assertEquals(UiStrings.exception_network_failure, safeUiErrorMessage(it))
        }
        try {
            withTimeout(1) { awaitCancellation() }
        } catch (error: TimeoutCancellationException) {
            assertEquals(UiStrings.exception_timeout, safeUiErrorMessage(error))
            assertEquals("UI operation failed [timeout]", safeUiErrorLogSummary(error))
        }
    }

    @Test
    fun cancelledUiActionStillPropagatesCancellation() = runTest {
        val job = launchUi { throw CancellationException("cancelled by user") }
        job.join()
        assertTrue(job.isCancelled)
    }

    @Test
    fun unknownErrorNeverReadsMessageOrStringRepresentation() {
        val error = object : Exception() {
            override val message: String get() = error("message contains private details")
            override fun toString(): String = error("exception contains private details")
        }
        assertEquals(UiStrings.exception_unknown, safeUiErrorMessage(error))
        assertEquals("UI operation failed [unknown]", safeUiErrorLogSummary(error))
    }

    @Test
    fun commonFailuresMapToReadableMessagesWithoutShowingDetails() {
        assertEquals(UiStrings.exception_network_failure, safeUiErrorMessage(UnknownHostException("private.example?token=secret")))
        assertEquals(UiStrings.exception_timeout, safeUiErrorMessage(SocketTimeoutException("secret endpoint")))
        assertEquals(UiStrings.exception_timeout, safeUiErrorMessage(TimeoutException("secret endpoint")))
        assertEquals(UiStrings.exception_permission_denied, safeUiErrorMessage(SecurityException("private path")))
        assertEquals(
            UiStrings.exception_network_failure,
            safeUiErrorMessage(IOException("private URL", UnknownHostException("secret host"))),
        )
        assertEquals(UiStrings.exception_io_failure, safeUiErrorMessage(IOException("/private/path")))
    }

    @Test
    fun unknownFailureUsesGenericSafeFallbackAndSafeLogSummary() {
        val error = IllegalStateException("api_key=secret")
        assertEquals(UiStrings.exception_unknown, safeUiErrorMessage(error))
        assertEquals("UI operation failed [unknown]", safeUiErrorLogSummary(error))
    }
}
