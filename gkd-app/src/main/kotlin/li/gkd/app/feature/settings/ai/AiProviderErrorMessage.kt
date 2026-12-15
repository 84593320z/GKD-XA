package li.gkd.app.feature.settings.ai

import li.gkd.app.text.UiStrings
import li.gkd.app.ui.share.safeUiErrorMessage
import li.gkd.app.util.AiHttpFailure
import li.gkd.app.util.localizedHint

internal data class AiProviderFeedback(val text: String, val isError: Boolean = false)

/** Keep provider error text useful without exposing exception messages or credentials. */
internal fun aiProviderFailureFeedback(action: String, error: Throwable): AiProviderFeedback =
    AiProviderFeedback(
        UiStrings.ai_provider_failure_message(
            action,
            if (error is AiHttpFailure) error.localizedHint() else safeUiErrorMessage(error),
        ),
        isError = true,
    )
