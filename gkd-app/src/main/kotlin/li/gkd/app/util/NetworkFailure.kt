package li.gkd.app.util

import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.ResponseException
import io.ktor.utils.io.ClosedByteChannelException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * 只归纳传输层失败（对齐上游 70f89350 的 networkFailureSummary）：这类失败打全栈没有
 * 信息量，一行摘要足够排障；未知失败只记录异常类型，避免输出请求 URL 或其他敏感信息。
 */
fun networkFailureSummary(error: Throwable): String? =
    when (error) {
        is ResponseException -> "HTTP ${error.response.status.value}"
        is HttpRequestTimeoutException,
        is SocketTimeoutException -> "network timeout"
        is UnknownHostException -> "DNS resolution failed"
        is ConnectException,
        is NoRouteToHostException -> "connection unavailable"
        is SocketException -> "socket connection failed"
        is SSLException -> "TLS ${error.javaClass.simpleName}"
        is ClosedByteChannelException -> "connection closed"
        else -> null
    }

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
