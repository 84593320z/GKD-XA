package li.gkd.app

import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private const val MAX_PENDING_LAUNCH_INTENTS = 16

/** A request leaves the queue before execution, so accept, cancel, and failure are all one-shot. */
internal enum class LaunchIntentDispatchOutcome {
    ACCEPTED,
    USER_CANCELLED,
}

/** Main-thread FIFO: only one suspend handler runs, and an in-flight request is never retried. */
internal class LaunchIntentDispatchState<T : Any>(
    initialPendingIntents: Iterable<T> = emptyList(),
    private val maxPendingIntents: Int = MAX_PENDING_LAUNCH_INTENTS,
) {
    private val pending = initialPendingIntents.take(maxPendingIntents).toMutableList()
    private var draining = false
    private var dispatching = false

    @Synchronized
    fun enqueue(intent: T): Boolean {
        if (pending.size >= maxPendingIntents) return false
        pending += intent
        return true
    }

    @Synchronized
    fun pendingIntents(): List<T> = pending.toList()

    @Synchronized
    fun hasOutstandingRequests(): Boolean = pending.isNotEmpty() || dispatching

    suspend fun dispatchPending(
        dispatch: suspend (T) -> LaunchIntentDispatchOutcome,
        onFailure: suspend (Exception) -> Unit,
    ) {
        synchronized(this) {
            if (draining) return
            draining = true
        }
        try {
            while (true) {
                val nextIntent = synchronized(this) {
                    if (pending.isEmpty()) null else pending.removeAt(0)
                } ?: break
                synchronized(this) { dispatching = true }
                try {
                    // Accepted and explicitly cancelled requests are both final; never replay them.
                    dispatch(nextIntent)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    // The consumer reports a visible error. Do not retry a possibly partially applied write.
                    onFailure(failure)
                } finally {
                    synchronized(this) { dispatching = false }
                }
            }
        } finally {
            synchronized(this) { draining = false }
        }
    }

    companion object {
        /** Only a truly first Activity creation may seed from the platform launch Intent. */
        fun <T : Any> restore(
            isRestored: Boolean,
            originalLaunchIntent: T?,
        ): LaunchIntentDispatchState<T> = LaunchIntentDispatchState(
            if (isRestored) emptyList() else listOfNotNull(originalLaunchIntent),
        )
    }
}

/** Survives Activity configuration changes without serializing Intent payloads into a Bundle. */
internal class LaunchIntentDispatchViewModel : ViewModel() {
    private val state = LaunchIntentDispatchState<Intent>()
    private var dispatchJob: Job? = null

    fun enqueue(intent: Intent): Boolean = state.enqueue(Intent(intent))

    fun hasOutstandingRequests(): Boolean = state.hasOutstandingRequests()

    fun dispatchPending(
        dispatch: suspend (Intent) -> LaunchIntentDispatchOutcome,
        onFailure: suspend (Exception) -> Unit,
    ) {
        if (dispatchJob?.isActive == true) return
        dispatchJob = viewModelScope.launch {
            state.dispatchPending(dispatch, onFailure)
        }
    }
}
