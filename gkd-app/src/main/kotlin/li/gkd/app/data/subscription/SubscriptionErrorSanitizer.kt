package li.gkd.app.data.subscription

import li.gkd.app.util.networkFailureSummary

/** Returns a diagnostic suitable for UI/state without exposing arbitrary exception messages. */
internal fun safeSubscriptionErrorMessage(error: Throwable): String {
    var current: Throwable? = error
    repeat(16) {
        val cause = current ?: return@repeat
        networkFailureSummary(cause)?.let { return it }
        val next = cause.cause
        if (next === cause) return@repeat
        current = next
    }
    return error::class.simpleName ?: "Exception"
}

/** Drops the original message, stack and cause before keeping an exception in observable state. */
internal fun sanitizeSubscriptionError(error: Throwable): Exception =
    Exception(safeSubscriptionErrorMessage(error))
