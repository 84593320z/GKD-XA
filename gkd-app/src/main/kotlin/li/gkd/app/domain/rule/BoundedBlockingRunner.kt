package li.gkd.app.domain.rule

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CompletableFuture
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

internal sealed interface BoundedBlockingOutcome<out T : Any> {
    data class Completed<T : Any>(val value: T?) : BoundedBlockingOutcome<T>
    object Busy : BoundedBlockingOutcome<Nothing>
    object TimedOut : BoundedBlockingOutcome<Nothing>

    fun valueOrNull(): T? = when (this) {
        is Completed -> value
        Busy, TimedOut -> null
    }
}

/**
 * A deadline abandons the result, not the underlying Binder call. Unfinished calls
 * retain their worker slot; the zero-capacity queue rejects further work instead
 * of spawning more threads or accumulating requests. Blocks must not mutate state.
 */
internal class BoundedBlockingRunner(workerCount: Int, name: String) : AutoCloseable {
    private val nextThread = AtomicInteger()
    private val executor = ThreadPoolExecutor(
        workerCount, workerCount, 0L, TimeUnit.MILLISECONDS, SynchronousQueue(),
        { task -> Thread(task, "$name-${nextThread.incrementAndGet()}").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )

    private fun <T : Any> submit(
        onDiscard: (T) -> Unit,
        onNotStarted: () -> Unit,
        block: () -> T?,
    ): CompletableFuture<BoundedBlockingOutcome<T>> {
        val result = CompletableFuture<BoundedBlockingOutcome<T>>()
        try {
            executor.execute {
                val value = try {
                    block()
                } catch (_: Exception) {
                    null
                }
                val outcome = BoundedBlockingOutcome.Completed(value)
                if (!result.complete(outcome) && value != null) onDiscard(value)
            }
        } catch (_: RejectedExecutionException) {
            onNotStarted()
            result.complete(BoundedBlockingOutcome.Busy)
        }
        return result
    }

    suspend fun <T : Any> runOutcome(
        timeoutMillis: Long,
        onDiscard: (T) -> Unit = {},
        onNotStarted: () -> Unit = {},
        block: () -> T?,
    ): BoundedBlockingOutcome<T> {
        require(timeoutMillis > 0)
        var submitted = false
        try {
            return withTimeoutOrNull<BoundedBlockingOutcome<T>>(timeoutMillis) {
                suspendCancellableCoroutine<BoundedBlockingOutcome<T>> { continuation ->
                    if (!continuation.isActive) return@suspendCancellableCoroutine
                    submitted = true
                    val result = submit(onDiscard, onNotStarted, block)
                    continuation.invokeOnCancellation { result.cancel(false) }
                    result.whenComplete { outcome, error ->
                        if (error == null && outcome != null) {
                            continuation.resume(outcome) { _, abandoned, _ ->
                                abandoned.valueOrNull()?.let(onDiscard)
                            }
                        }
                    }
                }
            } ?: BoundedBlockingOutcome.TimedOut
        } finally {
            if (!submitted) onNotStarted()
        }
    }

    /** Compatibility adapter for callsites that only need a nullable value. */
    suspend fun <T : Any> run(
        timeoutMillis: Long,
        onDiscard: (T) -> Unit = {},
        onNotStarted: () -> Unit = {},
        block: () -> T?,
    ): T? = runOutcome(timeoutMillis, onDiscard, onNotStarted, block).valueOrNull()

    /** For synchronous selector adapters; the worker still owns any late result. */
    fun <T : Any> callOutcome(
        timeoutMillis: Long,
        onDiscard: (T) -> Unit = {},
        block: () -> T?,
    ): BoundedBlockingOutcome<T> {
        require(timeoutMillis > 0)
        val result = submit(onDiscard, {}, block)
        return try {
            result.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            abandon(result, onDiscard)
            BoundedBlockingOutcome.TimedOut
        } catch (_: InterruptedException) {
            abandon(result, onDiscard)
            Thread.currentThread().interrupt()
            BoundedBlockingOutcome.TimedOut
        }
    }

    /** Compatibility adapter for synchronous selectors that only need a nullable value. */
    fun <T : Any> call(
        timeoutMillis: Long,
        onDiscard: (T) -> Unit = {},
        block: () -> T?,
    ): T? = callOutcome(timeoutMillis, onDiscard, block).valueOrNull()

    private fun <T : Any> abandon(
        result: CompletableFuture<BoundedBlockingOutcome<T>>,
        onDiscard: (T) -> Unit,
    ) {
        // Completion can win the race immediately after get() times out.
        if (!result.cancel(false)) result.getNow(null)?.valueOrNull()?.let(onDiscard)
    }

    override fun close() {
        executor.shutdownNow()
    }
}
