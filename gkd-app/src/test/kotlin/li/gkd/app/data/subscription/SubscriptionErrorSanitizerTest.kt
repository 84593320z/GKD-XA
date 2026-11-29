package li.gkd.app.data.subscription

import java.net.UnknownHostException
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame

class SubscriptionErrorSanitizerTest {
    @Test
    fun unknownMessagesAreReplacedWithExceptionType() {
        val secret = "https://example.test/?token=synthetic-secret"
        val error = IllegalStateException(secret)

        assertEquals("IllegalStateException", safeSubscriptionErrorMessage(error))
        val sanitized = sanitizeSubscriptionError(error)
        assertEquals("IllegalStateException", sanitized.message)
        assertNotSame(error, sanitized)
        org.junit.Assert.assertNull(sanitized.cause)
        assertFalse(sanitized.toString().contains(secret))
    }

    @Test
    fun wrappedNetworkFailuresUseSafeTransportSummary() {
        val error = IllegalStateException(
            "failed for https://example.test/?key=private",
            UnknownHostException("private.example.test"),
        )

        assertEquals("DNS resolution failed", safeSubscriptionErrorMessage(error))
        assertEquals("DNS resolution failed", sanitizeSubscriptionError(error).message)
    }
}
