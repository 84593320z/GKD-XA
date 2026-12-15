package li.gkd.app.util

import li.gkd.app.data.settings.MiuixBlurPreference
import li.gkd.app.text.UiStrings

sealed class MiuixBlurModeOption(
    override val value: MiuixBlurPreference,
    private val labelText: () -> String,
) : Option<MiuixBlurPreference> {
    override val label: String get() = labelText()
    override val options: List<Option<MiuixBlurPreference>> get() = allOptions

    data object Automatic : MiuixBlurModeOption(MiuixBlurPreference.AUTO, UiStrings::miuix_blur_auto)
    data object ForceOn : MiuixBlurModeOption(MiuixBlurPreference.ENABLED, UiStrings::miuix_blur_force_on)
    data object ForceOff : MiuixBlurModeOption(MiuixBlurPreference.DISABLED, UiStrings::miuix_blur_force_off)

    companion object {
        private val allOptions: List<MiuixBlurModeOption> by lazy { listOf(Automatic, ForceOn, ForceOff) }
        fun forPreference(value: MiuixBlurPreference): MiuixBlurModeOption = allOptions.first { it.value == value }
    }
}
