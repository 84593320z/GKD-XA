package li.gkd.app.util

import li.gkd.app.text.UiStrings

internal fun AiHttpFailure.localizedHint(): String = when (kind) {
    AiHttpFailureKind.Authentication -> UiStrings.ai_more_auth_failed
    AiHttpFailureKind.Balance -> UiStrings.ai_more_insufficient_balance
    AiHttpFailureKind.RateLimit -> UiStrings.ai_more_rate_limit
    AiHttpFailureKind.Endpoint -> UiStrings.ai_more_endpoint_not_found
    AiHttpFailureKind.TokenLimit -> UiStrings.ai_more_token_limit
    AiHttpFailureKind.Provider -> UiStrings.ai_more_provider_error
    AiHttpFailureKind.Unknown -> UiStrings.ai_more_connection_failed
}
