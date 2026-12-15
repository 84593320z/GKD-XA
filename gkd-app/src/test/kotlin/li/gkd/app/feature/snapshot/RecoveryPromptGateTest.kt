package li.gkd.app.feature.snapshot

import li.gkd.app.platform.lifecycle.RecoveryPromptGate
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryPromptGateTest {
    @Test
    fun configurationChangeKeepsPromptVisibleWithoutReprompting() {
        val gate = RecoveryPromptGate()

        assertTrue(gate.onActivityResumed(recoveryBlocked = true))
        assertFalse(gate.onActivityStopped(isChangingConfigurations = true))
        assertFalse(gate.onActivityResumed(recoveryBlocked = true))

        assertTrue(gate.onActivityStopped(isChangingConfigurations = false))
        assertTrue(gate.onActivityResumed(recoveryBlocked = true))
    }
}
