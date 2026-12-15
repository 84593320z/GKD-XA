package li.gkd.app.ui.component.effect

import android.app.Application
import android.os.Build
import li.gkd.app.data.settings.MiuixBlurPreference
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class RuntimeShaderSupportTest {
    private fun state(
        sdkInt: Int = Build.VERSION.SDK_INT,
        lowRam: Boolean = false,
        lowPerformance: Boolean = false,
        powerSave: Boolean = false,
    ) = RuntimeShaderDeviceState(
        sdkInt = sdkInt,
        lowRamDevice = lowRam,
        lowPerformanceDevice = lowPerformance,
        powerSaveMode = powerSave,
    )

    @Test
    fun normalApi33DeviceEnablesBlurByDefault() {
        assertTrue(shouldEnableMiuixBlurByDefault(state()))
        assertTrue(isRuntimeShaderSupported())
    }

    @Test
    fun lowRamLowPerformanceAndPowerSaveEachDisableTheDefault() {
        assertFalse(shouldEnableMiuixBlurByDefault(state(lowRam = true)))
        assertFalse(shouldEnableMiuixBlurByDefault(state(lowPerformance = true)))
        assertFalse(shouldEnableMiuixBlurByDefault(state(powerSave = true)))
    }

    @Test
    fun automaticPreferenceTracksCurrentDeviceState() {
        val normalState = state()
        assertTrue(shouldUseMiuixBlur(true, MiuixBlurPreference.AUTO, normalState))
        assertFalse(shouldUseMiuixBlur(true, MiuixBlurPreference.AUTO, state(lowRam = true)))
        assertFalse(shouldUseMiuixBlur(true, MiuixBlurPreference.AUTO, state(lowPerformance = true)))
        assertFalse(shouldUseMiuixBlur(true, MiuixBlurPreference.AUTO, state(powerSave = true)))
        assertTrue(shouldUseMiuixBlur(true, MiuixBlurPreference.AUTO, normalState))
        assertFalse(shouldUseMiuixBlur(true, MiuixBlurPreference.AUTO, state(sdkInt = 32)))
    }

    @Test
    fun explicitPreferenceOverridesHeuristicsButNotShaderApiRequirement() {
        val constrained = state(lowRam = true, lowPerformance = true, powerSave = true)
        assertTrue(shouldUseMiuixBlur(true, MiuixBlurPreference.ENABLED, constrained))
        assertFalse(shouldUseMiuixBlur(true, MiuixBlurPreference.DISABLED, state()))
        assertFalse(shouldUseMiuixBlur(true, MiuixBlurPreference.ENABLED, state(sdkInt = 32)))
        assertFalse(shouldUseMiuixBlur(false, MiuixBlurPreference.ENABLED, state()))
    }
}
