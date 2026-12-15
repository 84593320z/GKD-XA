package li.gkd.app.ui.share

import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.ResponseException
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import li.gkd.app.data.subscription.SanitizedSubscriptionFailure
import li.gkd.app.data.subscription.SubscriptionLinkFailure
import li.gkd.app.text.UiStrings
import li.gkd.app.util.DownloadPublishException
import li.gkd.app.util.LogUtils
import li.gkd.app.util.ToastUtils.toast
import li.gkd.app.util.isPermissionDenial
import li.songe.codeorigin.CallSite
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

fun CoroutineScope.launchUi(
    context: CoroutineContext = EmptyCoroutineContext,
    start: CoroutineStart = CoroutineStart.DEFAULT,
    @CallSite loc: String = "",
    block: suspend CoroutineScope.() -> Unit,
): Job = launch(context, start) {
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logUiError("launchUi", e, loc = loc)
        toast(
            safeUiErrorMessage(e),
            forced = true,
            loc = "",
        )
    }
}

private enum class SafeUiErrorCategory(val logName: String) {
    NETWORK("network"),
    TIMEOUT("timeout"),
    PERMISSION("permission"),
    DOWNLOAD_PUBLISH("download_publish"),
    IO("io"),
    UNKNOWN("unknown"),
}

private fun safeUiErrorCategory(error: Throwable): SafeUiErrorCategory {
    var current: Throwable? = error
    var hasIoFailure = false
    var depth = 0
    while (depth++ < 16) {
        val cause = current ?: break
        if (cause.isPermissionDenial()) return SafeUiErrorCategory.PERMISSION
        when (cause) {
            is SocketTimeoutException, is HttpRequestTimeoutException,
            is TimeoutException, is TimeoutCancellationException -> return SafeUiErrorCategory.TIMEOUT
            is UnknownHostException, is SocketException, is SSLException, is ResponseException ->
                return SafeUiErrorCategory.NETWORK
            is DownloadPublishException -> return SafeUiErrorCategory.DOWNLOAD_PUBLISH
            is IOException -> hasIoFailure = true
        }
        val next = cause.cause
        current = next?.takeUnless { it === cause }
    }
    return if (hasIoFailure) SafeUiErrorCategory.IO else SafeUiErrorCategory.UNKNOWN
}

internal fun isUiPermissionFailure(error: Throwable): Boolean =
    safeUiErrorCategory(error) == SafeUiErrorCategory.PERMISSION

internal fun safeUiErrorLogSummary(error: Throwable): String =
    "UI operation failed [${safeUiErrorCategory(error).logName}]"

internal fun logUiError(operation: String, error: Throwable, @CallSite loc: String = "") {
    LogUtils.d(operation, safeUiErrorLogSummary(error), error.javaClass.name, loc = loc)
}

internal fun safeUiErrorMessage(error: Throwable, fallback: String = UiStrings.exception_unknown): String {
    // Only these domain failures construct their own, already sanitized user-facing text.
    if (error is SanitizedSubscriptionFailure || error is SubscriptionLinkFailure || error is MissingSubscriptionException) {
        return error.message?.takeIf { it.isNotBlank() } ?: fallback
    }
    return when (safeUiErrorCategory(error)) {
        SafeUiErrorCategory.NETWORK -> UiStrings.exception_network_failure
        SafeUiErrorCategory.TIMEOUT -> UiStrings.exception_timeout
        SafeUiErrorCategory.PERMISSION -> UiStrings.exception_permission_denied
        SafeUiErrorCategory.DOWNLOAD_PUBLISH -> UiStrings.download_file_publish_failed
        SafeUiErrorCategory.IO -> UiStrings.exception_io_failure
        SafeUiErrorCategory.UNKNOWN -> fallback
    }
}

fun CoroutineScope.launchUiAction(
    context: CoroutineContext = EmptyCoroutineContext,
    start: CoroutineStart = CoroutineStart.DEFAULT,
    @CallSite loc: String = "",
    block: suspend CoroutineScope.() -> Unit,
): () -> Unit = {
    launchUi(context = context, start = start, loc = loc, block = block)
}

fun <T> CoroutineScope.launchUiAction(
    context: CoroutineContext = EmptyCoroutineContext,
    start: CoroutineStart = CoroutineStart.DEFAULT,
    @CallSite loc: String = "",
    block: suspend CoroutineScope.(T) -> Unit,
): (T) -> Unit = { value ->
    launchUi(context = context, start = start, loc = loc) { block(value) }
}
