package li.gkd.app.util

import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.ResponseException
import io.ktor.utils.io.ClosedByteChannelException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

internal class DownloadHttpStatusException(val status: Int) : IOException("HTTP $status")

/** Retain only the failure kind and safe diagnostic fields, never the request or its cause. */
internal sealed class NetworkFailure(val summary: String) {
    class Http(val status: Int) : NetworkFailure("HTTP $status")
    data object Timeout : NetworkFailure("network timeout")
    data object Dns : NetworkFailure("DNS resolution failed")
    data object Unavailable : NetworkFailure("connection unavailable")
    data object Socket : NetworkFailure("socket connection failed")
    class Tls(type: String) : NetworkFailure("TLS $type")
    data object Closed : NetworkFailure("connection closed")
}

internal fun networkFailure(error: Throwable): NetworkFailure? =
    when (error) {
        is ResponseException -> NetworkFailure.Http(error.response.status.value)
        is DownloadHttpStatusException -> NetworkFailure.Http(error.status)
        is HttpRequestTimeoutException,
        is SocketTimeoutException -> NetworkFailure.Timeout
        is UnknownHostException -> NetworkFailure.Dns
        is ConnectException,
        is NoRouteToHostException -> NetworkFailure.Unavailable
        is SocketException -> NetworkFailure.Socket
        is SSLException -> NetworkFailure.Tls(error.javaClass.simpleName)
        is ClosedByteChannelException -> NetworkFailure.Closed
        else -> null
    }

fun networkFailureSummary(error: Throwable): String? = networkFailure(error)?.summary

/** 记录安全的传输摘要或异常类型；不要将任意异常消息/堆栈写入日志。 */
fun logNetworkFailure(operation: String, error: Exception) {
    val summary = networkFailureSummary(error)
    if (summary != null) {
        LogUtils.d("$operation: $summary")
    } else {
        val type = error.javaClass.simpleName
        LogUtils.d("$operation: $type")
    }
}
