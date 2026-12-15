package li.gkd.app.data.subscription

import java.io.File
import java.io.IOException
import java.net.UnknownHostException
import li.gkd.app.text.UiStrings
import li.gkd.app.util.DownloadHttpStatusException
import li.gkd.app.util.networkFailureSummary
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

class SubscriptionErrorSanitizerTest {
    @Test
    fun unknownMessagesAreReplacedWithExceptionType() {
        val secret = "https://example.test/?token=synthetic-secret"
        val error = IllegalStateException(secret)

        assertEquals("IllegalStateException", safeSubscriptionErrorMessage(error))
        val sanitized = sanitizeSubscriptionError(error)
        assertEquals("IllegalStateException", sanitized.message)
        assertNotSame(error, sanitized)
        assertNull(sanitized.cause)
        assertFalse(sanitized.toString().contains(secret))
    }

    @Test
    fun filePermissionFailuresKeepTheirCategoryWithoutExposingPaths() {
        val privatePath = "/private/subscription.json"
        for (error in listOf(
            java.nio.file.AccessDeniedException(privatePath),
            kotlin.io.AccessDeniedException(File(privatePath)),
            SecurityException(privatePath),
        )) {
            val wrapped = IOException(privatePath, error)
            assertEquals(UiStrings.exception_permission_denied, safeSubscriptionErrorMessage(error))
            val safe = sanitizeSubscriptionError(wrapped)
            assertTrue(safe is SecurityException)
            assertEquals(UiStrings.exception_permission_denied, safe.message)
            assertNull(safe.cause)
            assertFalse(safe.toString().contains(privatePath))
        }
    }

    @Test
    fun ordinaryIoErrorsAreNotClassifiedByUntrustedMessageText() {
        assertEquals("IOException", safeSubscriptionErrorMessage(IOException("AccessDeniedException: /private")))
    }

    @Test
    fun wrappedNetworkFailuresUseSafeTransportSummary() {
        val error = IllegalStateException(
            "failed for https://example.test/?key=private",
            UnknownHostException("private.example.test"),
        )

        assertEquals("DNS resolution failed", networkFailureSummary(error.cause!!))
        assertEquals(UiStrings.subscription_network_dns, safeSubscriptionErrorMessage(error))
        val safe = sanitizeSubscriptionError(error)
        assertTrue(safe is SanitizedSubscriptionFailure)
        assertEquals(UiStrings.subscription_network_dns, safe.message)
        assertNull(safe.cause)
        assertEquals(safe.message, safeSubscriptionErrorMessage(safe))
    }

    @Test
    fun networkHintsKeepOnlyTypedDetailsAndDoNotParseExceptionText() {
        val cases = listOf(
            DownloadHttpStatusException(503) to UiStrings.subscription_http_status(503),
            java.net.SocketTimeoutException("private") to UiStrings.subscription_network_timeout,
            java.net.SocketException("private") to UiStrings.subscription_network_socket,
            javax.net.ssl.SSLHandshakeException("private") to UiStrings.subscription_network_tls,
            java.net.NoRouteToHostException("private") to UiStrings.subscription_network_unavailable,
            io.ktor.utils.io.ClosedByteChannelException(IOException("private")) to UiStrings.subscription_network_closed,
        )
        for ((cause, hint) in cases) {
            val safe = sanitizeSubscriptionError(IOException("private", cause))
            assertEquals(hint, safe.message)
            assertNull(safe.cause)
            assertFalse(safe.toString().contains("private"))
        }
        assertEquals("IOException", safeSubscriptionErrorMessage(IOException("HTTP 503")))
        val upgraded = SubscriptionHttpsUpgradeException(IOException("private"))
        assertEquals(UiStrings.subscription_https_upgrade_failed(UiStrings.subscription_update_url_request_failed), upgraded.message)
    }
}
