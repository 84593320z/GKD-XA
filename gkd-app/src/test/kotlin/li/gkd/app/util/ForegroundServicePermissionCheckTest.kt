package li.gkd.app.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundServicePermissionCheckTest {
    @Test
    fun quietModeNeverInvokesToastProducingPermissionCheck() {
        var toastChecks = 0
        var quietChecks = 0

        val result = checkPermissionWithToastPolicy(
            toastOnFailure = false,
            checkWithToast = { toastChecks++; true },
            checkQuietly = { quietChecks++; false },
        )

        assertFalse(result)
        assertTrue(toastChecks == 0)
        assertTrue(quietChecks == 1)
    }

    @Test
    fun interactiveModeUsesToastProducingPermissionCheck() {
        var toastChecks = 0
        var quietChecks = 0

        val result = checkPermissionWithToastPolicy(
            toastOnFailure = true,
            checkWithToast = { toastChecks++; true },
            checkQuietly = { quietChecks++; false },
        )

        assertTrue(result)
        assertTrue(toastChecks == 1)
        assertTrue(quietChecks == 0)
    }
}
