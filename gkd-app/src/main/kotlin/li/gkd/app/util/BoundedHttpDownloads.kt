package li.gkd.app.util

import io.ktor.client.HttpClient
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException

/** Count the decoded bytes as well as checking Content-Length; chunked bodies have no length. */
internal suspend fun ByteReadChannel.readBoundedBytes(maxBytes: Int): ByteArray {
    require(maxBytes > 0)
    val output = ByteArrayOutputStream(minOf(maxBytes, 8192))
    val buffer = ByteArray(minOf(maxBytes + 1L, 8192L).toInt())
    while (true) {
        val count = readAvailable(buffer, 0, minOf(buffer.size.toLong(), maxBytes - output.size() + 1L).toInt())
        if (count == -1) break
        if (count == 0) continue
        if (count > maxBytes - output.size()) throw IOException("HTTP response exceeds $maxBytes bytes")
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}

private suspend fun <T : Any> withIoTimeout(timeoutMillis: Long, block: suspend () -> T): T =
    withTimeoutOrNull(timeoutMillis) { block() }
        ?: throw SocketTimeoutException("HTTP request timed out after ${timeoutMillis}ms")

internal suspend fun HttpClient.downloadTextBounded(
    url: String,
    maxBytes: Int = 8 * 1024 * 1024,
    timeoutMillis: Long = 60_000,
    validateResponseUrl: (String) -> Unit = {},
): String = withIoTimeout(timeoutMillis) {
    prepareGet(url).execute { response ->
        validateResponseUrl(response.call.request.url.toString())
        if (response.status.value !in 200..299) throw DownloadHttpStatusException(response.status.value)
        val declared = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (declared != null && (declared < 0 || declared > maxBytes)) {
            throw IOException("HTTP response exceeds $maxBytes bytes")
        }
        response.bodyAsChannel().readBoundedBytes(maxBytes).toString(Charsets.UTF_8)
    }
}
