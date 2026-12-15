package li.gkd.app.ui.share

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import li.gkd.app.core.state.Loadable
import li.gkd.app.util.AppSortOption

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class UiStateSharingTest {
    private class TestVm(override val scope: CoroutineScope) : BaseViewModel()

    @Test
    fun uiStateStopsUpstreamFiveSecondsAfterLastSubscriber() = runTest {
        val vm = TestVm(backgroundScope)
        val source = MutableStateFlow(1)
        var active = 0
        val state = with(vm) {
            source.onStart { active++ }.onCompletion { active-- }
                .stateLoadable(WhileUiSubscribed)
        }
        runCurrent()
        assertEquals(0, active)
        assertEquals(Loadable.Loading, state.value)

        val subscriber = launch { state.collect {} }
        runCurrent()
        assertEquals(1, active)
        assertEquals(Loadable.Ready(1), state.value)

        subscriber.cancel()
        advanceTimeBy(4_999)
        runCurrent()
        assertEquals(1, active)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(0, active)

        // 停止后不再跟随上游，但保留最后的值，重新订阅时先显示旧值再刷新
        source.value = 2
        runCurrent()
        assertEquals(Loadable.Ready(1), state.value)
        val again = launch { state.collect {} }
        runCurrent()
        assertEquals(1, active)
        assertEquals(Loadable.Ready(2), state.value)
        again.cancel()
    }

    @Test
    fun sortSwitchCollectsOnlyTheSelectedOrderFlow() = runTest {
        val sortType = MutableStateFlow<AppSortOption>(AppSortOption.ByActionTime)
        val actionOrder = MutableStateFlow(listOf("first"))
        val visitOrder = MutableStateFlow(mapOf("first" to 1))
        var actionCollectors = 0
        var visitCollectors = 0
        var actionCancellations = 0
        var visitCancellations = 0
        val actionFlow = actionOrder.onStart { actionCollectors++ }.onCompletion { cause ->
            actionCollectors--
            if (cause is CancellationException) actionCancellations++
        }
        val visitFlow = visitOrder.onStart { visitCollectors++ }.onCompletion { cause ->
            visitCollectors--
            if (cause is CancellationException) visitCancellations++
        }
        val received = mutableListOf<Pair<List<String>, Map<String, Int>>>()
        val collector = launch {
            selectedAppOrderFlow(sortType, actionFlow, visitFlow).collect { received += it }
        }
        runCurrent()
        assertEquals(1, actionCollectors)
        assertEquals(0, visitCollectors)
        assertEquals(listOf("first"), received.last().first)

        sortType.value = AppSortOption.ByUsedTime
        runCurrent()
        assertEquals(0, actionCollectors)
        assertEquals(1, actionCancellations)
        assertEquals(1, visitCollectors)
        val afterSortSwitch = received.size
        actionOrder.value = listOf("ignored")
        runCurrent()
        assertEquals(afterSortSwitch, received.size)
        visitOrder.value = mapOf("recent" to 2)
        runCurrent()
        assertEquals(mapOf("recent" to 2), received.last().second)

        sortType.value = AppSortOption.ByAppName
        runCurrent()
        assertEquals(0, actionCollectors)
        assertEquals(0, visitCollectors)
        assertEquals(1, visitCancellations)
        assertEquals(emptyList<String>(), received.last().first)
        val byNameCount = received.size
        actionOrder.value = listOf("also ignored")
        visitOrder.value = mapOf("also ignored" to 3)
        runCurrent()
        assertEquals(byNameCount, received.size)

        sortType.value = AppSortOption.ByActionTime
        runCurrent()
        assertEquals(1, actionCollectors)
        assertEquals(0, visitCollectors)
        assertEquals(listOf("also ignored"), received.last().first)
        collector.cancel()
        runCurrent()
        assertEquals(0, actionCollectors)
        assertEquals(2, actionCancellations)
    }

    @Test
    fun appFilterInitialStateIsPendingAndComputationRunsOffCallerThread() = runTest {
        val callerThread = Thread.currentThread()
        var computationThread: Thread? = null
        val state = with(TestVm(backgroundScope)) {
            flow {
                computationThread = Thread.currentThread()
                emit(emptyList<String>())
            }.mapToAppFilterState().stateInit(
                AppFilterState.Pending,
                started = SharingStarted.Eagerly,
            )
        }

        assertEquals(AppFilterState.Pending, state.value)
        assertEquals(AppFilterState.Ready(emptyList<String>()), state.first { it is AppFilterState.Ready })
        assertNotEquals(callerThread, computationThread)
    }

    @Test
    fun pendingFilterStateIsNotAReadyEmptyList() {
        val pending: AppFilterState<List<String>> = AppFilterState.Pending
        val readyEmpty: AppFilterState<List<String>> = AppFilterState.Ready(emptyList())

        assertEquals(null, pending.readyOrNull())
        assertEquals(emptyList<String>(), readyEmpty.readyOrNull())
        assertNotEquals(pending, readyEmpty)
    }

    @Test
    fun eagerStateKeepsCollectingWithoutSubscribers() = runTest {
        val vm = TestVm(backgroundScope)
        val source = MutableStateFlow(1)
        val state = with(vm) { source.stateInit(0) }
        runCurrent()
        assertEquals(1, state.value)
        source.value = 2
        runCurrent()
        assertEquals(2, state.value)
    }

    @Test
    fun debounceAfterFirstEmitsFirstValueImmediately() = runTest {
        val source = flow {
            emit(1)
            delay(100)
            emit(2)
            delay(100)
            emit(3)
            delay(1_000)
            emit(4)
            delay(1_000)
        }
        val received = mutableListOf<Pair<Long, Int>>()
        val start = currentTime
        source.debounceAfterFirst(500).collect { received += (currentTime - start) to it }
        assertEquals(listOf(0L to 1, 700L to 3, 1_700L to 4), received)

        // 每次重新收集都立即拿到第一个值
        val restart = currentTime
        assertEquals(1, source.debounceAfterFirst(500).first())
        assertEquals(restart, currentTime)
    }
}
