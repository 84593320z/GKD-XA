package li.gkd.app.a11y

import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.atomicfu.AtomicRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import li.gkd.app.appRuntimeReady
import li.gkd.app.domain.rule.BoundedBlockingOutcome
import li.gkd.app.domain.rule.OwnedEventQueue
import li.gkd.app.domain.rule.QueryRequest
import li.gkd.app.domain.rule.QueryWakeup
import li.gkd.app.priv.CrashRecovery
import li.gkd.app.META
import li.gkd.app.data.ActionPerformer
import li.gkd.app.data.AppRule
import li.gkd.app.data.ResolvedRule
import li.gkd.app.data.RuleStatus
import li.gkd.app.platform.lifecycle.MainActivityVisibility
import li.gkd.app.service.EventService
import li.gkd.app.service.topAppIdFlow
import li.gkd.app.priv.privilegeContextFlow
import li.gkd.app.store.AppStore.actualBlockA11yAppList
import li.gkd.app.store.AppStore.storeFlow
import li.gkd.app.util.AndroidTarget
import li.gkd.app.util.launchLogged
import li.gkd.app.util.ToastUtils.showActionToast
import li.gkd.app.util.systemUiAppId
import java.util.concurrent.Executors
import kotlin.time.Duration.Companion.milliseconds


private val eventDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
private val queryDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
private val actionDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

private const val APP_ID_CACHE_TTL_MILLIS = 100L
private const val ROOT_BUSY_RETRY_DELAY_MILLIS = 10L

internal fun <T : Any> eventAppIdFromRootOutcome(
    eventAppId: String,
    outcome: BoundedBlockingOutcome<T>,
    readAppId: (T) -> String?,
    useEventAppIdOnUnavailable: Boolean = false,
    completedValueIsUnavailable: (T?) -> Boolean = { false },
): String? = when (outcome) {
    is BoundedBlockingOutcome.Completed -> {
        outcome.value?.let(readAppId) ?:
            if (useEventAppIdOnUnavailable && completedValueIsUnavailable(outcome.value)) eventAppId else null
    }
    BoundedBlockingOutcome.Busy, BoundedBlockingOutcome.TimedOut ->
        if (useEventAppIdOnUnavailable) eventAppId else null
}

internal suspend fun <T : Any> runRootOutcomeWithOneRetry(
    runAttempt: suspend () -> BoundedBlockingOutcome<T>,
    retryCompleted: (T?) -> Boolean = { false },
    retryDelayMillis: Long = ROOT_BUSY_RETRY_DELAY_MILLIS,
): BoundedBlockingOutcome<T> = runRootOutcomeWithinEventBudget(
    attemptBudgets = emptyList(),
    runAttempt = runAttempt,
    retryCompleted = retryCompleted,
    retryDelayMillis = retryDelayMillis,
)!!

internal suspend fun <T : Any> runRootOutcomeWithinEventBudget(
    attemptBudgets: List<RootAttemptBudget>,
    runAttempt: suspend () -> BoundedBlockingOutcome<T>,
    retryCompleted: (T?) -> Boolean = { false },
    retryDelayMillis: Long = ROOT_BUSY_RETRY_DELAY_MILLIS,
): BoundedBlockingOutcome<T>? {
    val budgets = attemptBudgets.distinct()
    if (!claimRootReadAttempt(budgets)) return null
    val first = runAttempt()
    val shouldRetry = when (first) {
        BoundedBlockingOutcome.Busy -> true
        BoundedBlockingOutcome.TimedOut -> false
        is BoundedBlockingOutcome.Completed -> retryCompleted(first.value)
    }
    if (!shouldRetry || budgets.any { !it.hasRemaining() }) return first

    delay(retryDelayMillis.milliseconds)
    if (!claimRootReadAttempt(budgets)) return first
    return runAttempt()
}

internal fun shouldReprocessEventAfterUnavailableRoot(
    rootUnavailable: Boolean,
    eventAppId: String,
    resolvedAppId: String?,
): Boolean = rootUnavailable && resolvedAppId != eventAppId

internal fun <T> claimUnavailableRootMismatchEvents(
    events: List<T>,
    rootUnavailable: Boolean,
    eventAppId: String,
    resolvedAppId: String?,
    hasRemainingAttempt: (T) -> Boolean,
    claimRetry: (T) -> Boolean,
): List<T> {
    if (!shouldReprocessEventAfterUnavailableRoot(rootUnavailable, eventAppId, resolvedAppId)) return emptyList()
    // Mixed batches keep retry budget per event; an exhausted entry cannot suppress later FIFO entries.
    return events.filter { hasRemainingAttempt(it) && claimRetry(it) }
}

internal fun shouldScheduleQueryRootRetry(
    outcome: BoundedBlockingOutcome<WindowRead>?,
    rootAttemptBudgetExhausted: Boolean = false,
): Boolean = when (outcome) {
    is BoundedBlockingOutcome.Completed -> outcome.value?.root == null
    BoundedBlockingOutcome.Busy, BoundedBlockingOutcome.TimedOut -> true
    // A mixed batch can fail the all-or-nothing budget check before the first read.
    null -> rootAttemptBudgetExhausted
}

internal fun <T : Any> OwnedEventQueue<T>.requeueQueryRootRetry(
    events: List<T>,
    retainedEvents: MutableSet<T>,
    canMatch: () -> Boolean,
    claimRetry: (T) -> Boolean,
    schedule: (Long) -> Unit,
): Boolean {
    if (events.isEmpty()) return false
    synchronized(this) {
        if (!canMatch()) return false
        val retryEvents = events.filter(claimRetry)
        if (retryEvents.isEmpty()) return false
        retryEvents.forEach(this::add)
        retainedEvents.addAll(retryEvents)
    }
    // Never transfer ownership to the queue without arranging its wakeup.
    schedule(ROOT_BUSY_RETRY_DELAY_MILLIS)
    return true
}

internal fun claimContextRootReadRetry(
    outcome: BoundedBlockingOutcome<*>?,
    hasRemainingAttempt: Boolean,
    retry: OneShotRetry,
): Boolean = when (outcome) {
    BoundedBlockingOutcome.Busy, BoundedBlockingOutcome.TimedOut -> hasRemainingAttempt && retry.claim()
    is BoundedBlockingOutcome.Completed, null -> false
}

internal inline fun forEachPriorityMatch(
    rules: List<ResolvedRule>,
    query: (ResolvedRule) -> A11yContextQueryResult?,
    crossinline onRootContention: (BoundedBlockingOutcome<*>) -> Unit,
    crossinline onRootBudgetExhausted: () -> Unit = {},
    onMatch: (ResolvedRule, AccessibilityNodeInfo) -> Unit,
) {
    for (rule in rules) {
        val result = query(rule) ?: continue
        if (result.rootAttemptBudgetExhausted) {
            onRootBudgetExhausted()
            continue
        }
        val outcome = result.rootReadOutcome
        if (outcome != null &&
            (outcome == BoundedBlockingOutcome.Busy || outcome == BoundedBlockingOutcome.TimedOut)
        ) {
            onRootContention(outcome)
            continue
        }
        if (outcome is BoundedBlockingOutcome.Completed && outcome.value == null) continue
        // Never submit a positive target whose root-dependent exclusions are unknown.
        // Later rules can still use this pass's source after readSource() consumed its snapshot.
        val target = result.node ?: continue
        onMatch(rule, target)
    }
}

internal suspend fun <E, N : Any> readQueryEventSource(
    events: List<E>,
    sameAs: (E, E) -> Boolean,
    readSource: suspend (E) -> N?,
    release: (N) -> Unit,
): N? {
    if (events.isEmpty() || !events.all { sameAs(it, events.first()) }) return null
    val latestEvents = events.takeLast(2)
    if (latestEvents.size == 1) return readSource(latestEvents.single())
    // Only use a source when the final two consecutive events agree.
    val previous = readSource(latestEvents[0])
    val latest = try { readSource(latestEvents[1]) } catch (e: Throwable) {
        previous?.let(release)
        throw e
    }
    val sameNode = latest != null && latest == previous
    if (previous !== latest) previous?.let(release)
    return if (sameNode) latest else { latest?.let(release); null }
}

/** Refresh before exposing a node to the cache. A late worker retains ownership until it exits. */
internal suspend fun <T : Any> refreshQuerySource(
    source: T,
    runner: li.gkd.app.domain.rule.BoundedBlockingRunner,
    timeoutMillis: Long = 100,
    release: (T) -> Unit,
    refresh: (T) -> Boolean,
): T? = runner.run(
    timeoutMillis = timeoutMillis,
    onDiscard = release,
    onNotStarted = { release(source) },
) {
    var refreshed = false
    try {
        refreshed = refresh(source)
        source.takeIf { refreshed }
    } finally {
        if (!refreshed) release(source)
    }
}

internal fun priorityRuleSkipReason(
    queryNodeAvailable: Boolean,
    priorityRuleCount: Int,
    queuedEventCount: Int,
): String? {
    if (queryNodeAvailable || priorityRuleCount == 0) return null
    return if (queuedEventCount == 0) "no query root and no queued events" else "no query root for $queuedEventCount queued event${if (queuedEventCount == 1) "" else "s"}"
}

internal fun <T> useEventSourceOrReadRoot(
    eventSource: T?,
    readRoot: () -> T?,
): T? = eventSource ?: readRoot()

internal class OneShotRetry {
    private var claimed = false

    @Synchronized
    fun claim(): Boolean {
        if (claimed) return false
        claimed = true
        return true
    }
}

internal class RootAttemptBudget(private val maxAttempts: Int = 2) {
    private var attempts = 0

    init { require(maxAttempts > 0) }

    fun hasRemaining(): Boolean = synchronized(lock) { attempts < maxAttempts }

    internal companion object {
        private val lock = Any()

        fun claimAll(budgets: List<RootAttemptBudget>): Boolean = synchronized(lock) {
            val distinctBudgets = budgets.distinct()
            if (distinctBudgets.any { it.attempts >= it.maxAttempts }) return@synchronized false
            distinctBudgets.forEach { it.attempts++ }
            true
        }
    }
}

internal fun claimRootReadAttempt(attemptBudgets: List<RootAttemptBudget>?): Boolean =
    attemptBudgets == null || RootAttemptBudget.claimAll(attemptBudgets)

internal suspend fun <T : Any> runRootOutcomeOnceWithinEventBudget(
    attemptBudgets: List<RootAttemptBudget>,
    runAttempt: suspend () -> BoundedBlockingOutcome<T>,
): BoundedBlockingOutcome<T>? {
    if (!claimRootReadAttempt(attemptBudgets)) return null
    return runAttempt()
}

internal class RootAttemptBudgetScope {
    private val activeBudgets = ThreadLocal<List<RootAttemptBudget>?>()

    fun claimAttempt(): Boolean = claimRootReadAttempt(activeBudgets.get())

    fun <T> withBudgets(budgets: List<RootAttemptBudget>?, block: () -> T): T {
        val previous = activeBudgets.get()
        if (budgets == null) activeBudgets.remove() else activeBudgets.set(budgets)
        return try {
            block()
        } finally {
            if (previous == null) activeBudgets.remove() else activeBudgets.set(previous)
        }
    }
}

internal data class WindowRead(val root: AccessibilityNodeInfo?, val failure: Throwable?)

/** Validate only. The calling query owns publication of this result to its root cache. */
internal fun resolveActiveWindow(
    outcome: BoundedBlockingOutcome<WindowRead>,
    isCurrent: Boolean,
    onFailure: (Throwable) -> Unit,
): BoundedBlockingOutcome<AccessibilityNodeInfo> = when (outcome) {
    BoundedBlockingOutcome.Busy -> BoundedBlockingOutcome.Busy
    BoundedBlockingOutcome.TimedOut -> BoundedBlockingOutcome.TimedOut
    is BoundedBlockingOutcome.Completed -> {
        val read = outcome.value
        if (isCurrent) {
            read?.failure?.let(onFailure)
            BoundedBlockingOutcome.Completed(read?.root)
        } else {
            read?.root?.recycleUnused()
            BoundedBlockingOutcome.Completed(null)
        }
    }
}

internal fun isRecentAppIdCacheHit(
    cachedAppId: String?,
    eventAppId: String,
    nowMillis: Long,
    cachedAtMillis: Long,
): Boolean =
    cachedAppId == eventAppId && nowMillis - cachedAtMillis <= APP_ID_CACHE_TTL_MILLIS

class A11yRuleEngine(private val service: A11yCommonImpl) {
    private val queryRootAttemptScope = RootAttemptBudgetScope()
    private val a11yContext = A11yContext(
        getRoot = { safeActiveWindow },
        canReadRoot = {
            val allowed = queryRootAttemptScope.claimAttempt()
            if (!allowed) {
                Log.d("A11yRuleEngine", "Skipping A11yContext root read: event root-attempt budget exhausted")
            }
            allowed
        },
        readRootOutcome = { readSafeActiveWindowOutcome() },
        discardRoot = { it.recycleUnused() },
    )
    private val effective get() = appRuntimeReady.isCompleted &&
        !CrashRecovery.isRecoveryBlocked && A11yRuntime.isEffective(service)
    private val hasOthersService = A11yRuntime.hasOtherService(service)

    fun onA11yConnected() {
        if (!effective) return
        if (storeFlow.value.enableBlockA11yAppList && !actualBlockA11yAppList.contains(topAppIdFlow.value)) {
            startQueryJob(byForced = true)
        }
    }

    fun onScreenForcedActive() {
        if (!effective) return
        // 关闭屏幕 -> Activity::onStop -> 点亮屏幕 -> Activity::onStart -> Activity::onResume
        A11yState.onScreenForcedActive()
        startQueryJob()
    }

    @Volatile
    private var lastWindowReadFailureAt = 0L

    @Volatile
    private var lastWindowReadFailureClass: String? = null

    // Workers return data only: abandoned reads must never write the engine cache.
    private fun readActiveWindow(): WindowRead = try {
        WindowRead(service.windowNodeInfo?.setGeneratedTime(), null)
    } catch (e: Exception) {
        WindowRead(null, e)
    }

    private suspend fun <T : Any> runRootWithOneRetry(
        timeoutMillis: Long,
        attemptBudgets: List<RootAttemptBudget> = emptyList(),
        onDiscard: (T) -> Unit = {},
        retryCompleted: (T?) -> Boolean = { false },
        block: () -> T?,
    ): BoundedBlockingOutcome<T>? = runRootOutcomeWithinEventBudget(
        attemptBudgets = attemptBudgets,
        runAttempt = { A11yBlockingCalls.root.runOutcome(timeoutMillis, onDiscard = onDiscard, block = block) },
        retryCompleted = retryCompleted,
    )

    private suspend fun <T : Any> runRootOnce(
        attemptBudgets: List<RootAttemptBudget>,
        timeoutMillis: Long,
        onDiscard: (T) -> Unit = {},
        block: () -> T?,
    ): BoundedBlockingOutcome<T>? = runRootOutcomeOnceWithinEventBudget(
        attemptBudgets = attemptBudgets,
        runAttempt = { A11yBlockingCalls.root.runOutcome(timeoutMillis, onDiscard = onDiscard, block = block) },
    )

    private fun acceptActiveWindow(
        outcome: BoundedBlockingOutcome<WindowRead>,
        expectedActivity: ActivityRule,
    ): BoundedBlockingOutcome<AccessibilityNodeInfo> = resolveActiveWindow(
        outcome, isCurrent = effective && activityRuleFlow.value === expectedActivity,
    ) { failure ->
        val failureClass = failure.javaClass.name
        val now = ruleNow()
        if (failureClass != lastWindowReadFailureClass || now - lastWindowReadFailureAt > 60_000L) {
            lastWindowReadFailureClass = failureClass
            lastWindowReadFailureAt = now
            Log.d("A11yRuleEngine", "safeActiveWindow failed: $failureClass: "+failure.message)
        }
    }

    private fun readSafeActiveWindowOutcome(): BoundedBlockingOutcome<AccessibilityNodeInfo> {
        if (!effective) return BoundedBlockingOutcome.Completed(null)
        val expectedActivity = activityRuleFlow.value
        val outcome = A11yBlockingCalls.root.callOutcome(
            timeoutMillis = 500,
            onDiscard = { it.root?.recycleUnused() },
            block = ::readActiveWindow,
        )
        return acceptActiveWindow(outcome, expectedActivity)
    }

    internal suspend fun readActionWindowOutcome(
        expectedActivity: ActivityRule,
        expectedLease: Any,
    ): BoundedBlockingOutcome<AccessibilityNodeInfo> {
        if (!effective || activityRuleFlow.value !== expectedActivity) {
            return BoundedBlockingOutcome.Completed(null)
        }
        val outcome = A11yBlockingCalls.root.runOutcome(
            timeoutMillis = 500,
            onDiscard = { it.root?.recycleUnused() },
            block = ::readActiveWindow,
        )
        // A handoff can restore this very service under a new lease during the read.
        if (A11yRuntime.generation(service) !== expectedLease) {
            outcome.valueOrNull()?.root?.recycleUnused()
            return BoundedBlockingOutcome.Completed(null)
        }
        return acceptActiveWindow(outcome, expectedActivity)
    }

    val safeActiveWindow: AccessibilityNodeInfo?
        get() = readSafeActiveWindowOutcome().valueOrNull()

    private val scope get() = service.scope

    @Volatile
    private var latestStateEvent: A11yEvent? = null
    // Identity only. RPC must also notice a window change before top-activity resolution finishes.
    internal val windowGeneration: Any? get() = latestStateEvent
    private var lastContentEventTime = 0L
    private var lastEventTime = 0L
    private data class AppIdResolution(val appId: String?, val rootUnavailable: Boolean)

    private class QueuedEvent(val event: A11yEvent, val generation: MatchGeneration?) {
        var queryActivity: ActivityRule? = null
        private val appIdRetry = OneShotRetry()
        private val queryRootRetry = OneShotRetry()
        val rootAttemptBudget = RootAttemptBudget()

        fun claimAppIdRetry(): Boolean = appIdRetry.claim()
        fun claimQueryRootRetry(): Boolean =
            rootAttemptBudget.hasRemaining() && queryRootRetry.claim()
        fun claimContextRootRetry(outcome: BoundedBlockingOutcome<*>?): Boolean =
            claimContextRootReadRetry(outcome, rootAttemptBudget.hasRemaining(), queryRootRetry)
        fun canAttemptRootRead(): Boolean = rootAttemptBudget.hasRemaining()

        fun sameAs(other: QueuedEvent): Boolean =
            (generation?.sameAs(other.generation) ?: (other.generation == null)) && event.sameAs(other.event)

        fun close() = event.close()
    }

    private val eventDeque = OwnedEventQueue(256, QueuedEvent::sameAs, QueuedEvent::close)
    private val queryEvents = OwnedEventQueue(256, QueuedEvent::sameAs, QueuedEvent::close)
    private val eventWakeup = Channel<Unit>(Channel.CONFLATED)
    private var trailingQueryJob: Job? = null
    private var trailingQueryGeneration: MatchGeneration? = null

    init {
        scope.coroutineContext[Job]?.invokeOnCompletion {
            eventWakeup.close()
            eventDeque.close()
            queryEvents.close()
        }
        scope.launchLogged(eventDispatcher) {
            for (ignored in eventWakeup) {
                while (true) {
                    val batch = eventDeque.takePrefix()
                    if (batch.isEmpty()) break
                    try {
                        consumeEvent(batch)
                    } catch (e: CancellationException) {
                        currentCoroutineContext().ensureActive()
                    } catch (e: Exception) {
                        Log.e("A11yRuleEngine", "consumeEvent failed", e)
                    }
                }
            }
        }
    }
    fun onA11yEvent(event: AccessibilityEvent?) {
        if (!effective) return
        if (!event.isUseful()) return
        // 拒绝副屏无障碍事件
        if (AndroidTarget.TIRAMISU && event.displayId != Display.DEFAULT_DISPLAY) return
        val generation = captureMatchGeneration()
        onA11yFeatEvent(event)
        if (event.eventType == CONTENT_CHANGED) {
            if (!isInteractive) return // 屏幕关闭后仍然有无障碍事件 type:2048, time:8094, app:com.miui.aod, cls:android.widget.TextView
            if (event.packageName == systemUiAppId && event.packageName != currentTopActivity.appId) return
        }
        // 过滤部分输入法事件
        if (event.packageName == imeAppId && currentTopActivity.appId != imeAppId) {
            if (event.recordCount == 0 && event.action == 0 && !event.isFullScreen) return
        }
        // 直接丢弃自身事件，自行更新 topActivity
        if (
            (event.eventType == CONTENT_CHANGED || !MainActivityVisibility.isVisible) &&
            event.packageName == META.appId
        ) return

        val a11yEvent = event.toA11yEvent() ?: return
        if (a11yEvent.type == CONTENT_CHANGED) {
            // 防止 content 类型事件过快
            if (a11yEvent.time - lastContentEventTime < 100 && a11yEvent.time - appChangeTime > 5000 && a11yEvent.time - lastTriggerTime > 3000) {
                a11yEvent.close()
                scheduleTrailingQuery(generation)
                return
            }
            lastContentEventTime = a11yEvent.time
        }
        EventService.logEvent(event)
        if (META.debuggable) {
            Log.d(
                "onNewA11yEvent",
                "type:${event.eventType}, time:${event.eventTime - lastEventTime}, app:${event.packageName}, cls:${event.className}"
            )
        }
        if (event.eventTime < lastEventTime) {
            // 某些应用会发送负时间事件, 直接丢弃
            // type:32, time:-104, app:com.miui.home, cls:com.miui.home.launcher.Launcher
            a11yEvent.close()
            return
        }
        lastEventTime = event.eventTime
        if (event.eventType == STATE_CHANGED) {
            latestStateEvent = a11yEvent
        }
        eventDeque.add(QueuedEvent(a11yEvent, generation))
        eventWakeup.trySend(Unit)
    }

    private suspend fun consumeEvent(consumedEvents: List<QueuedEvent>) {
        val retainedEvents = mutableSetOf<QueuedEvent>()
        try {
            if (!effective) return
            val latest = consumedEvents.last()
            val latestEvent = latest.event
            val evAppId = latestEvent.appId
            val evActivityId = latestEvent.name
            val oldAppId = currentTopActivity.appId
            // A validated state-change event uses its package when the root read is unavailable.
            val useEventAppIdOnUnavailable = oldAppId != evAppId &&
                latestEvent.type == STATE_CHANGED && A11yState.withTopActivityLock {
                    isActivity(evAppId, evActivityId)
                }
            val rootAttemptBudgets = consumedEvents.map { it.rootAttemptBudget }.distinct()
            val appIdResolution = if (oldAppId == evAppId) AppIdResolution(evAppId, false) else
                getTimeoutAppId(evAppId, useEventAppIdOnUnavailable, rootAttemptBudgets)
            val rightAppId = appIdResolution.appId
            if (!effective) return
            if (rightAppId != null && rightAppId == evAppId && latestEvent.type == STATE_CHANGED) {
                A11yState.withTopActivityLock {
                    if (isActivity(evAppId, evActivityId)) updateTopActivity(evAppId, evActivityId)
                }
            }
            if (rightAppId != null && rightAppId != currentTopActivity.appId) {
                val topCpn = getTimeoutTopCpn()
                if (!effective) return
                A11yState.withTopActivityLock {
                    if (topCpn?.packageName == rightAppId) {
                        updateTopActivity(topCpn.packageName, topCpn.className)
                    } else {
                        updateTopActivity(rightAppId, null)
                    }
                }
            }
            val activityRule = activityRuleFlow.value
            val generation = latest.generation ?: return
            if (evAppId != rightAppId || activityRule.skipConsumeEvent) {
                val unavailableMismatch = shouldReprocessEventAfterUnavailableRoot(
                    appIdResolution.rootUnavailable, evAppId, rightAppId,
                )
                val retryEvents = claimUnavailableRootMismatchEvents(
                    events = consumedEvents,
                    rootUnavailable = appIdResolution.rootUnavailable,
                    eventAppId = evAppId,
                    resolvedAppId = rightAppId,
                    hasRemainingAttempt = QueuedEvent::canAttemptRootRead,
                    claimRetry = QueuedEvent::claimAppIdRetry,
                )
                if (retryEvents.isNotEmpty()) {
                    retryEvents.forEach(eventDeque::add)
                    retainedEvents.addAll(retryEvents)
                    // Re-enter once after a bounded delay; the same event budget caps all later root IPCs.
                    delay(ROOT_BUSY_RETRY_DELAY_MILLIS.milliseconds)
                } else if (unavailableMismatch && rootAttemptBudgets.all { it.hasRemaining() }) {
                    Log.d("A11yRuleEngine", "Dropping app-switch event after its one unavailable-root reprocess: event=$evAppId foreground=$rightAppId")
                } else if (unavailableMismatch) {
                    Log.d("A11yRuleEngine", "Dropping app-switch event after root-attempt budget exhausted: event=$evAppId foreground=$rightAppId")
                }
                return
            }
            synchronized(queryEvents) {
                if (!canMatch(generation)) return
                consumedEvents.forEach {
                    it.queryActivity = activityRule
                    queryEvents.add(it)
                }
                retainedEvents.addAll(consumedEvents)
            }
            a11yContext.interruptKey++
            startQueryJob(byEvent = true, generation = generation)
        } finally {
            consumedEvents.filterNot { it in retainedEvents }.forEach(QueuedEvent::close)
        }
    }

    private var lastGetAppIdTime = 0L
    private var lastAppId: String? = null
    private suspend fun getTimeoutAppId(
        eventAppId: String,
        useEventAppIdOnUnavailable: Boolean,
        attemptBudgets: List<RootAttemptBudget>,
    ): AppIdResolution {
        if (isRecentAppIdCacheHit(lastAppId, eventAppId, ruleNow(), lastGetAppIdTime)) {
            return AppIdResolution(lastAppId, false)
        }
        // Leave the event's one bounded reprocess available; query-root reads share this same budget.
        val outcome = runRootOnce(
            attemptBudgets = attemptBudgets,
            timeoutMillis = 100,
            onDiscard = { it.root?.recycleUnused() },
            block = ::readActiveWindow,
        )
        val rootUnavailable = when (outcome) {
            null, BoundedBlockingOutcome.Busy, BoundedBlockingOutcome.TimedOut -> true
            is BoundedBlockingOutcome.Completed -> outcome.value?.root == null
        }
        val rootAppId = outcome?.valueOrNull()?.root?.packageName?.toString()
        val appId = try {
            outcome?.let { readOutcome ->
                eventAppIdFromRootOutcome(
                    eventAppId = eventAppId,
                    outcome = readOutcome,
                    readAppId = { it.root?.packageName?.toString() },
                    useEventAppIdOnUnavailable = useEventAppIdOnUnavailable,
                    completedValueIsUnavailable = { it?.root == null },
                )
            }
        } finally {
            outcome?.valueOrNull()?.root?.recycleUnused()
        }
        val usedEventFallback = useEventAppIdOnUnavailable && rootUnavailable && rootAppId == null && appId == eventAppId
        val resolvedAppId = appId ?: getTimeoutTopCpn()?.packageName
        // Do not let one validated event's fallback become a cache hit for a later unvalidated event.
        lastAppId = if (usedEventFallback) null else resolvedAppId
        lastGetAppIdTime = ruleNow()
        return AppIdResolution(resolvedAppId, rootUnavailable)
    }

    private suspend fun getTimeoutTopCpn() = A11yBlockingCalls.foreground.run(100) {
        privilegeContextFlow.value?.topCpn()
    }

    private suspend fun getTimeoutActiveWindow(
        attemptBudgets: List<RootAttemptBudget> = emptyList(),
    ): BoundedBlockingOutcome<WindowRead>? = runRootWithOneRetry(
        timeoutMillis = 500,
        attemptBudgets = attemptBudgets,
        onDiscard = { it.root?.recycleUnused() },
        retryCompleted = { it?.root == null },
        block = ::readActiveWindow,
    )

    private fun captureMatchGeneration(): MatchGeneration? {
        if (!appRuntimeReady.isCompleted || CrashRecovery.isRecoveryBlocked) return null
        val settings = storeFlow.value
        val serviceGeneration = A11yRuntime.generation(service) ?: return null
        return if (settings.enableMatch) MatchGeneration(settings, serviceGeneration) else null
    }

    private fun canMatch(generation: MatchGeneration): Boolean {
        if (!appRuntimeReady.isCompleted || CrashRecovery.isRecoveryBlocked) return false
        val settings = storeFlow.value
        return generation.canSubmit(settings, settings.enableMatch, A11yRuntime.generation(service))
    }

    private class ScheduledQuery(val generation: MatchGeneration, val request: QueryRequest<ResolvedRule>)

    private val queryWakeup = QueryWakeup<ScheduledQuery> { a, b ->
        if (a.generation.sameAs(b.generation)) ScheduledQuery(b.generation, a.request.merge(b.request))
        else if (canMatch(b.generation)) b else a
    }

    private fun startQueryJob(
        byEvent: Boolean = false,
        byForced: Boolean = false,
        byDelayRule: ResolvedRule? = null,
        generation: MatchGeneration? = captureMatchGeneration(),
    ) {
        if (generation == null || !canMatch(generation)) return
        if (activityRuleFlow.value.currentRules.isEmpty()) return
        if (!byEvent && service.justStarted && !hasOthersService) return checkFutureStartJob(generation)
        val request = QueryRequest(byEvent, byForced, byDelayRule == null, setOfNotNull(byDelayRule))
        if (!queryWakeup.request(ScheduledQuery(generation, request))) return
        scope.launchLogged(queryDispatcher) {
            var lastGeneration: MatchGeneration? = null
            while (true) {
                val next = queryWakeup.takeOrFinish() ?: break
                if (!canMatch(next.generation)) continue
                lastGeneration = next.generation
                try {
                    val request = next.request
                    queryAction(next.generation, request.byEvent, request.byForced,
                        if (request.normal) null else request.delayRules)
                } catch (e: CancellationException) {
                    // Selector interruption is recoverable; service cancellation is not.
                    currentCoroutineContext().ensureActive()
                } catch (e: Exception) {
                    Log.e("A11yRuleEngine", "queryAction failed", e)
                }
            }
            lastGeneration?.let(::checkFutureStartJob)
        }
    }

    @Synchronized
    private fun scheduleTrailingQuery(generation: MatchGeneration?) {
        if (generation == null || !canMatch(generation)) return
        trailingQueryGeneration = generation
        if (trailingQueryJob?.isActive == true) return
        val job = scope.launch(actionDispatcher, start = CoroutineStart.LAZY) {
            delay(200.milliseconds)
            val self = currentCoroutineContext()[Job]
            val nextGeneration = synchronized(this@A11yRuleEngine) {
                if (trailingQueryJob !== self) return@launch
                trailingQueryJob = null
                trailingQueryGeneration.also { trailingQueryGeneration = null }
            } ?: return@launch
            startQueryJob(byEvent = true, generation = nextGeneration)
        }
        trailingQueryJob = job
        job.start()
    }

    private var futureStartJob: Job? = null
    private var futureStartGeneration: MatchGeneration? = null

    @Synchronized
    private fun checkFutureStartJob(generation: MatchGeneration) {
        if (!canMatch(generation)) return
        if (futureStartJob?.isActive == true && generation.sameAs(futureStartGeneration)) return
        val t = ruleNow()
        val byForced = if (t - lastTriggerTime < 3000L || t - appChangeTime < 3000L) false
            else if (activityRuleFlow.value.hasFeatureAction) true else return
        futureStartJob?.cancel()
        futureStartGeneration = generation
        futureStartJob = scope.launch(actionDispatcher) {
            delay(300.milliseconds)
            val job = currentCoroutineContext()[Job]
            synchronized(this@A11yRuleEngine) {
                if (futureStartJob !== job) return@launch
                futureStartJob = null
                futureStartGeneration = null
            }
            startQueryJob(byForced = byForced, generation = generation)
        }
    }

    private fun scheduleRuleDelay(
        slot: AtomicRef<Job?>, delayMillis: Long, generation: MatchGeneration, rule: ResolvedRule,
    ) {
        val job = scope.launch(actionDispatcher, start = CoroutineStart.LAZY) {
            delay(delayMillis.milliseconds)
            val self = currentCoroutineContext()[Job]
            if (slot.compareAndSet(self, null)) startQueryJob(byDelayRule = rule, generation = generation)
        }
        if (slot.compareAndSet(null, job)) {
            job.invokeOnCompletion { slot.compareAndSet(job, null) }
            job.start()
        } else {
            job.cancel()
        }
    }

    private suspend fun fixAppId(rightAppId: String, generation: MatchGeneration) {
        if (currentTopActivity.appId == rightAppId) return
        val topCpn = getTimeoutTopCpn()
        if (!canMatch(generation)) return
        A11yState.withTopActivityLock {
            if (topCpn?.packageName == rightAppId) {
                updateTopActivity(topCpn.packageName, topCpn.className)
            } else {
                updateTopActivity(rightAppId, null)
            }
        }
        scope.launch(actionDispatcher) {
            delay(300.milliseconds)
            startQueryJob(generation = generation)
        }
    }

    private suspend fun queryAction(
        generation: MatchGeneration,
        byEvent: Boolean = false,
        byForced: Boolean = false,
        delayRules: Set<ResolvedRule>? = null,
    ) {
        val tempStateEvent = latestStateEvent
        val drainedEvents = if (delayRules != null) emptyList() else synchronized(queryEvents) {
            if (!canMatch(generation)) return
            queryEvents.drain()
        }
        val retainedEvents = mutableSetOf<QueuedEvent>()
        try {
            val activityRule = A11yState.currentRule
            val currentEvents = drainedEvents.filter {
                generation.sameAs(it.generation) && it.queryActivity === activityRule
            }
            val currentPage = A11yState.withTopActivityLock {
                if (!canMatch(generation) || checkOutDate(activityRule, tempStateEvent)) return@withTopActivityLock false
                activityRule.currentRules.forEach { rule ->
                    if (rule.status == RuleStatus.Status3 && rule.matchDelayJob.value == null) {
                        scheduleRuleDelay(rule.matchDelayJob, rule.matchDelay, generation, rule)
                    }
                }
                true
            }
            if (!currentPage) return
            if (activityRule.skipMatch) {
                // 如果当前应用没有规则/暂停匹配, 则不去调用获取事件节点避免阻塞
                return
            }
            val source = readQueryEventSource(
                events = currentEvents,
                sameAs = QueuedEvent::sameAs,
                readSource = { it.event.readSource() },
                release = { it.recycleUnused() },
            )
            val lastNode = source?.let { node ->
                refreshQuerySource(node, A11yBlockingCalls.source, release = { it.recycleUnused() }) {
                    it.refresh()
                }?.setGeneratedTime()
            }
            if (!canMatch(generation) || checkOutDate(activityRule, tempStateEvent)) {
                lastNode?.recycleUnused()
                return
            }
            if (!a11yContext.clearOldActivityNodeCache(activityRule) && byEvent) {
                a11yContext.clearNodeCache(lastNode)
            }
            // Reuse one refreshed root for the full priority pass instead of issuing
            // one root IPC for every rule when the event source is unavailable.
            val queryRootBudgets = currentEvents.map { it.rootAttemptBudget }.distinct()
            // Keep the event source fast path synchronous; root fallback is suspend-safe here.
            val rootOutcome = if (lastNode == null) getTimeoutActiveWindow(queryRootBudgets) else null
            val rootAttemptBudgetExhausted = lastNode == null && rootOutcome == null
            val queryNode = lastNode ?: rootOutcome?.let { acceptActiveWindow(it, activityRule).valueOrNull() }
            if (lastNode == null) {
                val rootIsCurrent = A11yState.withTopActivityLock {
                    if (!canMatch(generation) || activityRuleFlow.value !== activityRule) false
                    else {
                        a11yContext.rootCache.value = queryNode
                        true
                    }
                }
                if (!rootIsCurrent) {
                    queryNode?.recycleUnused()
                    return
                }
            }
            fun queueRootRetry(claimRetry: (QueuedEvent) -> Boolean) = queryEvents.requeueQueryRootRetry(
                events = currentEvents,
                retainedEvents = retainedEvents,
                canMatch = { canMatch(generation) },
                claimRetry = claimRetry,
                schedule = { delayMillis ->
                    scope.launch(actionDispatcher) {
                        delay(delayMillis.milliseconds)
                        startQueryJob(byEvent = true, generation = generation)
                    }
                },
            )
            val prioritySkipReason = priorityRuleSkipReason(
                queryNodeAvailable = queryNode != null,
                priorityRuleCount = activityRule.priorityRules.size,
                queuedEventCount = currentEvents.size,
            )
            if (prioritySkipReason != null) {
                val queuedForRetry = shouldScheduleQueryRootRetry(rootOutcome, rootAttemptBudgetExhausted) &&
                    queueRootRetry(QueuedEvent::claimQueryRootRetry)
                val outcomeName = if (rootAttemptBudgetExhausted) "event root-attempt budget exhausted" else when (val outcome = rootOutcome) {
                    is BoundedBlockingOutcome.Completed -> if (outcome.value?.root == null) "Completed(null root)" else "Completed(root)"
                    BoundedBlockingOutcome.Busy -> "Busy"
                    BoundedBlockingOutcome.TimedOut -> "TimedOut"
                    null -> "not requested"
                }
                val policy = if (queuedForRetry) "queued for one delayed retry" else "no bounded reprocess queued"
                Log.d("A11yRuleEngine", "Skipping ${activityRule.priorityRules.size} priority rules: $prioritySkipReason; root=$outcomeName; $policy")
            }
            forEachPriorityMatch(
                rules = activityRule.priorityRules,
                query = query@{ rule ->
                    currentCoroutineContext().ensureActive()
                    if (!canMatch(generation) || checkOutDate(activityRule, tempStateEvent)) return
                    if (delayRules != null && rule !in delayRules) return@query null
                    if (rule.status != RuleStatus.StatusOk) return@query null
                    if (byForced && !rule.checkForced()) return@query null
                    val nodeVal = queryNode ?: return@query null
                    val rightAppId = nodeVal.packageName?.toString() ?: return
                    val matchApp = rule.matchActivity(rightAppId)
                    if (currentTopActivity.appId != rightAppId || (!matchApp && rule is AppRule)) {
                        scope.launch(eventDispatcher) { fixAppId(rightAppId, generation) }
                        return
                    }
                    if (!matchApp) return@query null
                    queryRootAttemptScope.withBudgets(
                        budgets = queryRootBudgets.takeIf { currentEvents.isNotEmpty() },
                    ) { a11yContext.queryRuleWithRootOutcome(rule, nodeVal) }
                },
                onRootContention = { contextRootOutcome ->
                    val queuedForRetry = queueRootRetry { it.claimContextRootRetry(contextRootOutcome) }
                    val outcomeName = if (contextRootOutcome == BoundedBlockingOutcome.Busy) "Busy" else "TimedOut"
                    val policy = if (queuedForRetry) "queued for one delayed event retry" else "no bounded reprocess queued"
                    Log.d("A11yRuleEngine", "Skipping rule after matchRoot root read $outcomeName; $policy")
                },
                onRootBudgetExhausted = {
                    // The shared source does not make an exhausted event's root budget
                    // interchangeable with a fresh event's. Retry only the latter alone.
                    val queuedForRetry = queueRootRetry(QueuedEvent::claimQueryRootRetry)
                    val policy = if (queuedForRetry) "queued fresh events for one delayed retry" else "no bounded reprocess queued"
                    Log.d("A11yRuleEngine", "Skipping root-dependent rule after event root-attempt budget exhausted; $policy")
                },
            ) { rule, target ->
                // A selector may have blocked while another thread reset this same rule for
                // the next activity. Validate and register any delay under the reset lock.
                val decision = A11yState.withTopActivityLock {
                    prepareMatchedRule(
                        rule,
                        isCurrent = { canMatch(generation) && !checkOutDate(activityRule, tempStateEvent) },
                        schedule = { scheduleRuleDelay(rule.actionDelayJob, rule.actionDelay, generation, rule) },
                    )
                }
                when (decision) {
                    MatchedRuleDecision.Outdated -> return
                    MatchedRuleDecision.Delayed -> return@forEachPriorityMatch
                    MatchedRuleDecision.Ready -> Unit
                }
                val topActivity = activityRule.topActivity
                val actionLease = A11yRuntime.generation(service) ?: return
                val admission = A11yRuntime.newActionAdmission(
                    activity = activityRule,
                    service = service,
                    lease = actionLease,
                    isRuleEligible = { rule.status == RuleStatus.StatusOk },
                    canSubmit = { canMatch(generation) && latestStateEvent === tempStateEvent },
                )
                val outcome = performRuleAction(
                    rule = rule,
                    isCurrent = { !checkOutDate(activityRule, tempStateEvent) },
                    canSubmit = { canMatch(generation) },
                ) {
                    admission.performChecked { rule.performAction(target) }
                }
                val actionResult = when (outcome) {
                    RuleActionOutcome.SkipRule -> return@forEachPriorityMatch
                    RuleActionOutcome.AbortQuery -> return
                    is RuleActionOutcome.Performed -> outcome.result
                }
                if (actionResult.result) {
                    rule.recordAction()
                    scope.launch(actionDispatcher) {
                        delay(300.milliseconds)
                        startQueryJob(generation = generation)
                    }
                    if (actionResult.action != ActionPerformer.None.action) {
                        showActionToast(rule)
                    }
                    addActionLog(rule, topActivity, target, actionResult)
                    // The action may have changed the tree; the scheduled follow-up reads it once.
                    return
                }
            }
        } catch (_: ActionRejected) {
            scheduleTrailingQuery(captureMatchGeneration())
        } finally {
            drainedEvents.filterNot { it in retainedEvents }.forEach(QueuedEvent::close)
        }
    }

    private fun checkOutDate(
        activityRule: ActivityRule,
        stateEvent: A11yEvent?
    ): Boolean {
        val outdated = stateEvent !== latestStateEvent || activityRule !== A11yState.currentRule
        if (outdated) scheduleTrailingQuery(captureMatchGeneration())
        return outdated
    }

}
