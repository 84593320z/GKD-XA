package li.gkd.app.service

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class ExternalCallTokensDispatcherTest {
    @Test fun tokenFileOperationsRunOffCallerThread() = runBlocking {
        val callerThread = Thread.currentThread()

        val operationThread = withExternalCallTokenIo { Thread.currentThread() }

        assertNotSame(callerThread, operationThread)
    }

    @Test fun resetWaitsForInitializationWriteAfterTokenSnapshot() {
        val tokenLock = ExternalCallTokenCommandLock()
        var token = "old-token"
        val writtenTokens = Collections.synchronizedList(mutableListOf<String>())
        val tokenSnapshotted = CountDownLatch(1)
        val allowInitializationWrite = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()

        val initializer = Thread {
            try {
                tokenLock.initialize(token = { token }) { snapshot ->
                    tokenSnapshotted.countDown()
                    check(allowInitializationWrite.await(5, TimeUnit.SECONDS))
                    writtenTokens += snapshot
                }
            } catch (error: Throwable) {
                failure.compareAndSet(null, error)
            }
        }
        val resetter = Thread {
            try {
                tokenLock.withLock {
                    token = "new-token"
                    writtenTokens += token
                }
            } catch (error: Throwable) {
                failure.compareAndSet(null, error)
            }
        }

        initializer.start()
        try {
            assertTrue(tokenSnapshotted.await(5, TimeUnit.SECONDS))
            resetter.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (resetter.state != Thread.State.BLOCKED &&
                resetter.state != Thread.State.TERMINATED && System.nanoTime() < deadline
            ) {
                Thread.yield()
            }
            assertEquals("reset must wait for the initialization write", Thread.State.BLOCKED, resetter.state)
        } finally {
            allowInitializationWrite.countDown()
            initializer.join(5_000)
            resetter.join(5_000)
        }

        assertTrue("initializer thread did not finish", !initializer.isAlive)
        assertTrue("reset thread did not finish", !resetter.isAlive)
        failure.get()?.let { throw AssertionError("token command operation failed", it) }
        assertEquals(listOf("old-token", "new-token"), writtenTokens)
    }

    @Test fun commandScriptPreservesDataWithSpacesAndQuotes() {
        val shell = availablePosixShell()
        assumeTrue("POSIX shell is unavailable", shell != null)

        val directory = Files.createTempDirectory("expose-command-test").toFile()
        try {
            val scriptFile = File(directory, "expose.sh")
            val argumentsFile = File(directory, "arguments.txt")
            // Pass the sample through the environment so Windows command-line parsing preserves its quotes.
            val scriptArgs = "set -- 2 \"\$EXPOSE_TEST_DATA\"\n"
            val captureAm = "am() { printf '%s\\n' \"\$@\" > \"\$AM_ARGS_FILE\"; }\n"
            scriptFile.writeText(captureAm + scriptArgs + renderExposeCommandText("li.gkd/.service.ExposeService", "test-token"))
            val data = "words with 'single' and \"double\" quotes"
            val process = ProcessBuilder(requireNotNull(shell), scriptFile.absolutePath).apply {
                environment()["EXPOSE_TEST_DATA"] = data
                environment()["AM_ARGS_FILE"] = argumentsFile.absolutePath
            }.redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }

            assertEquals("script output: $output", 0, process.waitFor())
            assertEquals(
                listOf(
                    "start-foreground-service",
                    "-n",
                    "li.gkd/.service.ExposeService",
                    "--ei",
                    "expose",
                    "2",
                    "--es",
                    "data",
                    data,
                    "--es",
                    "token",
                    "test-token",
                ),
                argumentsFile.readLines(),
            )
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun availablePosixShell(): String? = listOf("sh", "bash").firstOrNull { shell ->
        try {
            ProcessBuilder(shell, "-c", "exit 0").start().waitFor() == 0
        } catch (_: IOException) {
            false
        }
    }
}
