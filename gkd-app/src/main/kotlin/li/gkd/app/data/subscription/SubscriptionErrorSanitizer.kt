package li.gkd.app.data.subscription

import li.gkd.app.text.UiStrings
import li.gkd.app.util.NetworkFailure
import li.gkd.app.util.isPermissionDenial
import li.gkd.app.util.networkFailure

/** Validation failures stored on an existing subscription never retain the rejected URL. */
internal sealed class SubscriptionLinkFailure : Exception() {
    class DuplicateUrl : SubscriptionLinkFailure() {
        override val message: String get() = UiStrings.subscription_duplicate_link
    }
    class IdMismatch : SubscriptionLinkFailure() {
        override val message: String get() = UiStrings.subscription_id_mismatched
    }
}

/** A snapshot can outlive a locale switch. Resolve the safe hint when the UI reads it. */
internal class SanitizedSubscriptionFailure(
    val failure: NetworkFailure?,
    private val upgraded: Boolean,
) : Exception() {
    override val message: String
        get() {
            val hint = when (failure) {
                is NetworkFailure.Http -> UiStrings.subscription_http_status(failure.status)
                NetworkFailure.Timeout -> UiStrings.subscription_network_timeout
                NetworkFailure.Dns -> UiStrings.subscription_network_dns
                NetworkFailure.Unavailable -> UiStrings.subscription_network_unavailable
                NetworkFailure.Socket -> UiStrings.subscription_network_socket
                is NetworkFailure.Tls -> UiStrings.subscription_network_tls
                NetworkFailure.Closed -> UiStrings.subscription_network_closed
                null -> UiStrings.subscription_update_url_request_failed
            }
            return if (upgraded) UiStrings.subscription_https_upgrade_failed(hint) else hint
        }
}

/** Returns a diagnostic suitable for UI/state without exposing arbitrary exception messages. */
internal fun safeSubscriptionErrorMessage(error: Throwable): String =
    sanitizeSubscriptionError(error).message.orEmpty()

/** Keep permission denials recognizable if the repository rethrows a sanitized load error. */
internal fun sanitizeSubscriptionError(error: Throwable): Exception {
    var current: Throwable? = error
    var upgraded = false
    for (depth in 0 until 16) {
        val cause = current ?: break
        if (cause.isPermissionDenial()) return SecurityException(UiStrings.exception_permission_denied)
        when (cause) {
            is SubscriptionHttpsUpgradeException -> upgraded = true
            is SubscriptionLinkFailure -> return cause
            is SanitizedSubscriptionFailure ->
                return if (upgraded) SanitizedSubscriptionFailure(cause.failure, true) else cause
        }
        networkFailure(cause)?.let { return SanitizedSubscriptionFailure(it, upgraded) }
        current = cause.cause?.takeUnless { it === cause }
    }
    if (upgraded) return SanitizedSubscriptionFailure(null, true)
    return Exception(error::class.simpleName ?: "Exception")
}
