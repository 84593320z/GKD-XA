package li.gkd.app.platform.lifecycle

import java.lang.ref.WeakReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull

/** Keeps only a weak reference while letting pending work wait for the next resume. */
internal class ResumedActivityRef<T : Any>(
    private val isUsable: (T) -> Boolean = { true },
) {
    private val resumed = MutableStateFlow<WeakReference<T>?>(null)

    fun currentOrNull(): T? = resumed.value?.get()?.takeIf(isUsable)

    fun onResume(activity: T) {
        resumed.value = WeakReference(activity)
    }

    fun onPause(activity: T) {
        if (resumed.value?.get() === activity) resumed.value = null
    }

    suspend fun await(): T {
        currentOrNull()?.let { return it }
        return resumed.mapNotNull { reference ->
            reference?.get()?.takeIf(isUsable)
        }.first()
    }
}
