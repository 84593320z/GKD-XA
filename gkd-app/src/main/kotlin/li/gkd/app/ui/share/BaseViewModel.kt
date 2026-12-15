package li.gkd.app.ui.share

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import li.gkd.app.core.state.Loadable

/**
 * 只给界面读取的状态：最后一个订阅者离开 5 秒后停止收集上游，保留最后的值。
 * 页面用 collectAsStateWithLifecycle 收集，Activity 退到后台后不再常驻计算；
 * 5 秒的余量覆盖旋转屏幕等配置变更。
 */
val WhileUiSubscribed: SharingStarted = SharingStarted.WhileSubscribed(5_000)

/** 每次收集的第一个值立即发出，之后的值按 [timeoutMillis] 防抖。 */
fun <T> Flow<T>.debounceAfterFirst(timeoutMillis: Long): Flow<T> = flow {
    var first = true
    emitAll(this@debounceAfterFirst.debounce {
        if (first) {
            first = false
            0L
        } else {
            timeoutMillis
        }
    })
}

abstract class BaseViewModel : ViewModel() {
    open val scope get() = viewModelScope

    fun <T> Flow<T>.stateInit(
        initialValue: T,
        started: SharingStarted = SharingStarted.Eagerly,
    ): StateFlow<T> {
        return stateIn(scope, started, initialValue)
    }

    fun <T : Any> Flow<T>.stateLoadable(
        started: SharingStarted = SharingStarted.Eagerly,
    ): StateFlow<Loadable<T>> {
        return map<T, Loadable<T>> { Loadable.Ready(it) }
            .catch { emit(Loadable.Failure(it)) }
            .stateIn(scope, started, Loadable.Loading)
    }

    protected fun requiredSubscription(id: Long) =
        RequiredSubscription(id, scope)

    fun <T, M> StateFlow<T>.mapNew(
        started: SharingStarted = SharingStarted.Eagerly,
        mapper: (value: T) -> M,
    ): StateFlow<M> = map { mapper(it) }.stateIn(
        scope, started, mapper(value)
    )

}
