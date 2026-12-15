package li.gkd.app.util

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import li.gkd.app.ui.fetchDocText
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import kotlin.concurrent.thread

class BoundedHttpDownloadsTest {
    @Test fun parentCancellationStillPropagatesAsCancellation() = runBlocking {
        var failure: Throwable? = null
        val parent = Job()
        val scope = CoroutineScope(coroutineContext + parent)
        HttpClient(MockEngine { delay(5_000); respond("late") }).use { client ->
            val request = scope.launch {
                try {
                    client.downloadTextBounded("https://example.invalid", timeoutMillis = 10_000)
                    failure = AssertionError("Request returned before parent cancellation")
                } catch (error: Throwable) {
                    failure = error
                }
            }
            delay(30)
            parent.cancel(CancellationException("caller cancelled"))
            request.join()
        }
        assertTrue("$failure", failure is CancellationException)
        assertFalse("$failure", failure is IOException)
        assertFalse("$failure", failure is TimeoutCancellationException)
    }

    @Test fun decodedBytesAreBoundedWithoutContentLength() = runBlocking {
        assertArrayEquals(byteArrayOf(1, 2, 3), ByteReadChannel(byteArrayOf(1, 2, 3)).readBoundedBytes(3))
        try {
            ByteReadChannel(ByteArray(4)).readBoundedBytes(3)
            fail("Oversized body accepted")
        } catch (_: IOException) { }
    }

    @Test fun rejectsOversizedDeclaredAndChunkedBodiesAndNonSuccess() = runBlocking {
        for ((body, headers, status) in listOf(
            Triple("abcd", headersOf(), HttpStatusCode.OK),
            Triple("abc", headersOf(HttpHeaders.ContentLength, "1000"), HttpStatusCode.OK),
            Triple("abc", headersOf(), HttpStatusCode.BadGateway),
        )) {
            HttpClient(MockEngine { respond(body, status, headers) }).use { client ->
                try { client.downloadTextBounded("https://example.invalid", 3); fail("Invalid response accepted") }
                catch (_: IOException) { }
            }
        }
    }

    @Test fun readsValidResponseAndReportsDeadlineAsIoFailure() = runBlocking {
        HttpClient(MockEngine { respond("abc") }).use { client ->
            assertEquals("abc", client.downloadTextBounded("https://example.invalid", 3))
        }
        HttpClient(MockEngine { delay(5_000); respond("late") }).use { client ->
            try { client.downloadTextBounded("https://example.invalid", timeoutMillis = 30); fail("No timeout") }
            catch (error: IOException) { assertTrue(error.message.orEmpty().contains("timed out")) }
        }
    }

    @Test fun documentationFetchRejectsNonSuccessStatusWithoutReadingBody() = runBlocking {
        // An open channel without a producer would suspend any reader. Ktor cancels the
        // channel on exit, so trying to read it afterwards cannot tell us who consumed it.
        val body = ByteChannel()
        HttpClient(MockEngine { respond(body, HttpStatusCode.NotFound) }).use { client ->
            val failure = runCatching {
                withTimeout(2_000) { client.fetchDocText("https://example.invalid/guide.md", 128) }
            }.exceptionOrNull()
            assertTrue("$failure", failure is IOException)
            assertEquals("Documentation fetch failed", failure?.message)
            assertTrue("The abandoned response should be closed", body.isClosedForRead)
        }
    }

    @Test fun transparentGzipIsBoundedByDecodedBytes() = runBlocking {
        val encoded = java.io.ByteArrayOutputStream().apply {
            GZIPOutputStream(this).use { it.write(ByteArray(16_384) { 65 }) }
        }.toByteArray()
        assertTrue(encoded.size < 128)
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val worker = thread(name = "bounded-http-gzip-fixture", isDaemon = true) {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val request = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                    while (request.readLine()?.isNotEmpty() == true) Unit
                    val output = socket.getOutputStream()
                    output.write(("HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\n" +
                        "Content-Length: ${encoded.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                    output.write(encoded)
                    output.flush()
                }
            }
            HttpClient(OkHttp) { install(HttpTimeout) }.use { client ->
                val failure = runCatching {
                    client.fetchDocText("http://127.0.0.1:${server.localPort}/gzip", maxBytes = 128)
                }.exceptionOrNull()
                assertTrue("$failure", failure is IOException)
                assertEquals("HTTP response exceeds 128 bytes", failure?.message)
            }
            worker.join(5_000)
            assertFalse(worker.isAlive)
        }
    }

    @Test fun chunkedOverflowCancelsTheLiveResponseBeforeItsBodyCompletes() = runBlocking {
        ChunkedOverflowServer().use { server ->
            HttpClient(OkHttp) { install(HttpTimeout) }.use { client ->
                val error = try {
                    client.fetchDocText(server.url, maxBytes = 32)
                    fail("Oversized chunked response was accepted")
                    null
                } catch (failure: IOException) {
                    failure
                }
                assertTrue("$error", error is IOException)
                assertTrue("Request completion did not cancel the live response", server.awaitClientClose())
            }
        }
    }

    private class ChunkedOverflowServer : AutoCloseable {
        private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        private val observed = CountDownLatch(1)
        @Volatile private var clientClosedBeforeBodyEnd = false
        @Volatile private var connection: java.net.Socket? = null
        private val worker = thread(name = "bounded-http-overflow-fixture") {
            try {
                server.accept().use { socket ->
                    connection = socket
                    socket.soTimeout = 2_000
                    val input = socket.getInputStream()
                    val reader = input.bufferedReader(Charsets.US_ASCII)
                    while (reader.readLine()?.isNotEmpty() == true) Unit
                    val output = socket.getOutputStream()
                    output.write(
                        "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Type: text/plain\r\n\r\n"
                            .toByteArray(Charsets.US_ASCII)
                    )
                    output.write("40\r\n".toByteArray(Charsets.US_ASCII))
                    output.write(ByteArray(64) { 'x'.code.toByte() })
                    output.write("\r\n".toByteArray(Charsets.US_ASCII))
                    output.flush()
                    try {
                        clientClosedBeforeBodyEnd = input.read() == -1
                    } catch (_: SocketException) {
                        clientClosedBeforeBodyEnd = true
                    } catch (_: SocketTimeoutException) {
                        clientClosedBeforeBodyEnd = false
                    } catch (_: IOException) {
                        clientClosedBeforeBodyEnd = true
                    } finally {
                        observed.countDown()
                    }
                }
            } catch (_: SocketException) {
                observed.countDown()
            } catch (_: IOException) {
                observed.countDown()
            }
        }

        val url: String get() = "http://127.0.0.1:${server.localPort}/oversized"

        fun awaitClientClose(): Boolean =
            observed.await(3, TimeUnit.SECONDS) && clientClosedBeforeBodyEnd

        override fun close() {
            server.close()
            runCatching { connection?.close() }
            worker.join(1_000)
        }
    }
}
