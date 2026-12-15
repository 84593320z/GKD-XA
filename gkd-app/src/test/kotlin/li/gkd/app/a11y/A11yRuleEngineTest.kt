package li.gkd.app.a11y

import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import li.gkd.app.data.ActionResult
import li.gkd.app.data.ResolvedRule
import li.gkd.app.data.RpcError
import li.gkd.app.data.RuleStatus
import li.gkd.app.domain.rule.BoundedBlockingOutcome
import li.gkd.app.domain.rule.BoundedBlockingRunner
import li.gkd.app.domain.rule.OwnedEventQueue
import li.gkd.app.text.UiStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

class A11yRuleEngineTest {

    @Test
    fun actionRootDistinguishesContentionTimeoutAndNoWindow() = runBlocking {
        suspend fun checkFailure(outcome: BoundedBlockingOutcome<String>, message: String, expectedAttempts: Int) {
            var attempts = 0
            val error = try {
                requireActionRoot { attempts++; outcome }
                error("Expected a root read failure")
            } catch (error: RpcError) {
                error
            }
            assertEquals(message, error.message)
            assertEquals(expectedAttempts, attempts)
        }
        checkFailure(BoundedBlockingOutcome.Busy, UiStrings.screen_nodes_busy, 2)
        checkFailure(BoundedBlockingOutcome.TimedOut, UiStrings.screen_nodes_timeout, 1)
        checkFailure(BoundedBlockingOutcome.Completed(null), UiStrings.screen_nodes_unavailable, 1)
    }

    @Test
    fun actionRootRecoversAfterShortContentionAndCancellationStopsTheRetry() = runBlocking {
        var attempts = 0
        val root = requireActionRoot {
            if (++attempts == 1) BoundedBlockingOutcome.Busy else BoundedBlockingOutcome.Completed("root")
        }
        assertEquals("root", root)
        assertEquals(2, attempts)

        attempts = 0
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            requireActionRoot<String> { attempts++; BoundedBlockingOutcome.Busy }
        }
        cancelled.cancelAndJoin()
        assertTrue(cancelled.isCancelled)
        assertEquals(1, attempts)
    }

    @Test
    fun busyRootReadRetriesExactlyOnceInTheEnginePath() = runBlocking {
        var attempts = 0
        val outcome: BoundedBlockingOutcome<String> = runRootOutcomeWithOneRetry(
            runAttempt = {
                attempts++
                if (attempts == 1) BoundedBlockingOutcome.Busy else BoundedBlockingOutcome.Completed("root")
            },
            retryDelayMillis = 0,
        )
        assertEquals(BoundedBlockingOutcome.Completed("root"), outcome)
        assertEquals(2, attempts)
    }

    @Test
    fun busyRootReadStopsAfterTheSecondBusyAttempt() = runBlocking {
        var attempts = 0
        val outcome: BoundedBlockingOutcome<String> = runRootOutcomeWithOneRetry(
            runAttempt = {
                attempts++
                BoundedBlockingOutcome.Busy
            },
            retryDelayMillis = 0,
        )
        assertEquals(BoundedBlockingOutcome.Busy, outcome)
        assertEquals(2, attempts)
    }

    @Test
    fun timeoutRootReadIsNotRetried() = runBlocking {
        var attempts = 0
        val outcome: BoundedBlockingOutcome<String> = runRootOutcomeWithOneRetry(
            runAttempt = {
                attempts++
                BoundedBlockingOutcome.TimedOut
            },
            retryDelayMillis = 0,
        )
        assertEquals(BoundedBlockingOutcome.TimedOut, outcome)
        assertEquals(1, attempts)
    }

    @Test
    fun timedOutSourceRefreshKeepsTheNodeOwnedUntilTheWorkerFinishes() = runBlocking {
        val runner = BoundedBlockingRunner(1, "source-refresh-ownership")
        val started = CountDownLatch(1)
        val finishWorker = CountDownLatch(1)
        val releases = AtomicInteger()
        try {
            val result = async(start = CoroutineStart.UNDISPATCHED) {
                refreshQuerySource(
                    source = Any(),
                    runner = runner,
                    timeoutMillis = 20,
                    release = { releases.incrementAndGet() },
                ) {
                    started.countDown()
                    finishWorker.await()
                    true
                }
            }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            assertNull(result.await())
            assertEquals("late refresh worker still owns the node", 0, releases.get())
            finishWorker.countDown()
            withTimeout(2_000) {
                while (releases.get() == 0) delay(1)
            }
            assertEquals(1, releases.get())
        } finally {
            finishWorker.countDown()
            runner.close()
        }
    }

    @Test
    fun completedNullRootIsNotRetriedWithoutARootPredicate() = runBlocking {
        var attempts = 0
        val outcome = runRootOutcomeWithOneRetry(
            runAttempt = {
                attempts++
                BoundedBlockingOutcome.Completed<String>(null)
            },
            retryDelayMillis = 0,
        )
        assertEquals(BoundedBlockingOutcome.Completed<String>(null), outcome)
        assertEquals(1, attempts)
    }

    @Test
    fun completedNullWindowRootRetriesExactlyOnceInTheEnginePath() = runBlocking {
        var attempts = 0
        val outcome: BoundedBlockingOutcome<WindowRead> = runRootOutcomeWithOneRetry(
            runAttempt = {
                attempts++
                BoundedBlockingOutcome.Completed(WindowRead(root = null, failure = null))
            },
            retryCompleted = { it?.root == null },
            retryDelayMillis = 0,
        )
        assertEquals(BoundedBlockingOutcome.Completed(WindowRead(root = null, failure = null)), outcome)
        assertEquals(2, attempts)
    }

    @Test
    fun completedNonNullValueIsNotRetriedEvenWhenPredicateOnlyMatchesNull() = runBlocking {
        var attempts = 0
        val outcome: BoundedBlockingOutcome<String> = runRootOutcomeWithOneRetry(
            runAttempt = {
                attempts++
                BoundedBlockingOutcome.Completed("root")
            },
            retryCompleted = { it == null },
            retryDelayMillis = 0,
        )
        assertEquals(BoundedBlockingOutcome.Completed("root"), outcome)
        assertEquals(1, attempts)
    }

    @Test
    fun eventPackageFallbackRequiresValidatedStateChangeAndUnavailableRoot() {
        val busy: BoundedBlockingOutcome<String> = BoundedBlockingOutcome.Busy
        val timedOut: BoundedBlockingOutcome<String> = BoundedBlockingOutcome.TimedOut
        assertEquals("com.event", eventAppIdFromRootOutcome("com.event", busy, { it }, true))
        assertEquals(null, eventAppIdFromRootOutcome("com.event", busy, { it }))
        assertEquals("com.event", eventAppIdFromRootOutcome("com.event", timedOut, { it }, true))
        assertEquals("com.foreground", eventAppIdFromRootOutcome("com.event", BoundedBlockingOutcome.Completed("com.foreground"), { it }, true))
        assertEquals(null, eventAppIdFromRootOutcome("com.event", BoundedBlockingOutcome.Completed<String>(null), { it }, true))
    }

    @Test
    fun completedNullWindowRootFallbackRequiresValidatedStateChange() {
        val outcome = BoundedBlockingOutcome.Completed(WindowRead(root = null, failure = null))
        val readAppId: (WindowRead) -> String? = { it.root?.packageName?.toString() }
        val unavailable: (WindowRead?) -> Boolean = { it?.root == null }

        assertEquals(null, eventAppIdFromRootOutcome(
            eventAppId = "com.event", outcome = outcome, readAppId = readAppId,
            useEventAppIdOnUnavailable = false, completedValueIsUnavailable = unavailable,
        ))
        assertEquals("com.event", eventAppIdFromRootOutcome(
            eventAppId = "com.event", outcome = outcome, readAppId = readAppId,
            useEventAppIdOnUnavailable = true, completedValueIsUnavailable = unavailable,
        ))
    }

    @Test
    fun timedOutRootSchedulesOneBoundedDelayedRetry() {
        assertTrue(shouldScheduleQueryRootRetry(BoundedBlockingOutcome.TimedOut))
        assertTrue(shouldScheduleQueryRootRetry(BoundedBlockingOutcome.Busy))
        assertTrue(shouldScheduleQueryRootRetry(BoundedBlockingOutcome.Completed(WindowRead(null, null))))
        assertFalse(shouldScheduleQueryRootRetry(null))
        val retry = OneShotRetry()
        assertTrue(retry.claim())
        assertFalse(retry.claim())
    }

    @Test
    fun mixedQueryRootBudgetsWakeOnlyTheFreshEventOnceWithoutAnotherIncomingEvent() = runBlocking {
        class Event {
            val budget = RootAttemptBudget()
            val retry = OneShotRetry()
            var closes = 0
            fun close() { closes++ }
        }

        val exhausted = Event()
        repeat(2) { assertTrue(claimRootReadAttempt(listOf(exhausted.budget))) }
        val fresh = Event()
        val queue = OwnedEventQueue<Event>(8, { _, _ -> true }, Event::close)
        val scheduled = mutableListOf<Long>()
        var reads = 0
        suspend fun runPass(): BoundedBlockingOutcome<WindowRead>? {
            val batch = queue.drain()
            val retained = mutableSetOf<Event>()
            try {
                val outcome = runRootOutcomeWithinEventBudget<WindowRead>(
                    attemptBudgets = batch.map { it.budget },
                    runAttempt = { reads++; BoundedBlockingOutcome.TimedOut },
                    retryDelayMillis = 0,
                )
                if (shouldScheduleQueryRootRetry(outcome, rootAttemptBudgetExhausted = outcome == null)) {
                    queue.requeueQueryRootRetry(
                        events = batch,
                        retainedEvents = retained,
                        canMatch = { true },
                        claimRetry = { it.budget.hasRemaining() && it.retry.claim() },
                        schedule = { scheduled += it },
                    )
                }
                return outcome
            } finally {
                batch.filterNot { it in retained }.forEach(Event::close)
            }
        }

        queue.add(exhausted)
        queue.add(fresh)
        assertEquals(null, runPass())
        assertEquals(0, reads)
        assertEquals(1, exhausted.closes)
        assertEquals(0, fresh.closes)
        assertEquals(listOf(10L), scheduled)

        // Dispatch only the recorded wakeup, with no external event to rescue the queue.
        assertEquals(BoundedBlockingOutcome.TimedOut, runPass())
        assertEquals(1, reads)
        assertTrue(fresh.budget.hasRemaining())
        assertEquals(listOf(10L), scheduled)
        assertTrue(queue.drain().isEmpty())
        assertEquals(1, exhausted.closes)
        assertEquals(1, fresh.closes)
    }

    @Test
    fun prioritySkipIsReportedEvenWithoutQueuedEvents() {
        assertEquals("no query root and no queued events", priorityRuleSkipReason(false, 2, 0))
        assertEquals("no query root for 1 queued event", priorityRuleSkipReason(false, 2, 1))
        assertEquals(null, priorityRuleSkipReason(true, 2, 0))
        assertEquals(null, priorityRuleSkipReason(false, 0, 0))
    }

    @Test
    fun eventRootAttemptBudgetCapsAttemptsAcrossReprocessingPasses() = runBlocking {
        val budget = RootAttemptBudget(maxAttempts = 2)
        var attempts = 0
        val appIdRead = runRootOutcomeWithinEventBudget(
            attemptBudgets = listOf(budget),
            runAttempt = { attempts++; BoundedBlockingOutcome.TimedOut },
            retryDelayMillis = 0,
        )
        val queryRead = runRootOutcomeWithinEventBudget(
            attemptBudgets = listOf(budget),
            runAttempt = { attempts++; BoundedBlockingOutcome.Busy },
            retryDelayMillis = 0,
        )
        val eventReprocess = runRootOutcomeWithinEventBudget(
            attemptBudgets = listOf(budget),
            runAttempt = { attempts++; BoundedBlockingOutcome.Completed("root") },
            retryDelayMillis = 0,
        )

        assertEquals(BoundedBlockingOutcome.TimedOut, appIdRead)
        assertEquals(BoundedBlockingOutcome.Busy, queryRead)
        assertEquals(null, eventReprocess)
        assertEquals(2, attempts)
    }

    @Test
    fun mismatchedEventIsReprocessedOnlyOnceAfterUnavailableRoot() {
        data class RetryEvent(val retry: OneShotRetry, val hasRemainingAttempt: Boolean)

        val event = RetryEvent(OneShotRetry(), hasRemainingAttempt = true)
        val reprocessed = claimUnavailableRootMismatchEvents(
            events = listOf(event),
            rootUnavailable = true,
            eventAppId = "com.event",
            resolvedAppId = "com.foreground",
            hasRemainingAttempt = { it.hasRemainingAttempt },
            claimRetry = { it.retry.claim() },
        )
        assertEquals(1, reprocessed.size)
        assertTrue(reprocessed.single() === event)

        val secondPass = claimUnavailableRootMismatchEvents(
            events = reprocessed,
            rootUnavailable = true,
            eventAppId = "com.event",
            resolvedAppId = "com.foreground",
            hasRemainingAttempt = { it.hasRemainingAttempt },
            claimRetry = { it.retry.claim() },
        )
        assertTrue(secondPass.isEmpty())
        assertTrue(claimUnavailableRootMismatchEvents(
            events = listOf(RetryEvent(OneShotRetry(), hasRemainingAttempt = false)),
            rootUnavailable = true,
            eventAppId = "com.event",
            resolvedAppId = "com.foreground",
            hasRemainingAttempt = { it.hasRemainingAttempt },
            claimRetry = { it.retry.claim() },
        ).isEmpty())
        assertFalse(shouldReprocessEventAfterUnavailableRoot(false, "com.event", "com.foreground"))
        assertFalse(shouldReprocessEventAfterUnavailableRoot(true, "com.event", "com.event"))
    }

    @Test
    fun mixedUnavailableRootBatchRequeuesOnlyFreshEventsInFifoOrder() {
        data class RetryEvent(
            val id: Int,
            val budget: RootAttemptBudget,
            val retry: OneShotRetry,
        ) : AutoCloseable {
            var closeCount = 0
            override fun close() { closeCount++ }
        }

        val closed = mutableListOf<Int>()
        val queue = OwnedEventQueue<RetryEvent>(8, { _, _ -> true }) { event ->
            event.close()
            closed += event.id
        }
        val exhausted = RetryEvent(1, RootAttemptBudget(maxAttempts = 1), OneShotRetry())
        val fresh = RetryEvent(2, RootAttemptBudget(maxAttempts = 2), OneShotRetry())
        val later = RetryEvent(3, RootAttemptBudget(maxAttempts = 2), OneShotRetry())
        try {
            assertTrue(claimRootReadAttempt(listOf(exhausted.budget)))
            queue.add(exhausted)
            queue.add(fresh)

            val batch = queue.takePrefix()
            val retryEvents = claimUnavailableRootMismatchEvents(
                events = batch,
                rootUnavailable = true,
                eventAppId = "com.event",
                resolvedAppId = "com.foreground",
                hasRemainingAttempt = { it.budget.hasRemaining() },
                claimRetry = { it.retry.claim() },
            )
            assertEquals(listOf(fresh), retryEvents)

            // A later event that arrived while the batch was being consumed stays first.
            queue.add(later)
            retryEvents.forEach(queue::add)
            batch.filterNot(retryEvents::contains).forEach {
                it.close()
                closed += it.id
            }

            val replay = queue.takePrefix()
            assertEquals(listOf(3, 2), replay.map { it.id })
            replay.forEach {
                it.close()
                closed += it.id
            }
            assertEquals(listOf(1, 3, 2), closed)
            assertEquals(1, exhausted.closeCount)
            assertEquals(1, fresh.closeCount)
            assertEquals(1, later.closeCount)
        } finally {
            queue.close()
        }
    }

    @Test
    fun rootContentionRetriesBusyOnceAfterDelayInEnginePath() = runBlocking {
        val runner = BoundedBlockingRunner(1, "engine-root-contention")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val attempts = AtomicInteger()
        try {
            val occupyingCall = async(start = CoroutineStart.UNDISPATCHED) {
                runner.runOutcome(2_000) { entered.countDown(); release.await(); 1 }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val rootRead = async(start = CoroutineStart.UNDISPATCHED) {
                runRootOutcomeWithOneRetry(
                    runAttempt = {
                        attempts.incrementAndGet()
                        runner.runOutcome(1_000) { 2 }
                    },
                    retryDelayMillis = 10,
                )
            }
            assertFalse(rootRead.isCompleted)
            release.countDown()
            assertEquals(BoundedBlockingOutcome.Completed(2), rootRead.await())
            assertEquals(2, attempts.get())
            assertEquals(BoundedBlockingOutcome.Completed(1), occupyingCall.await())
        } finally { release.countDown(); runner.close() }
    }

    @Test
    fun cachedAppIdOnlyAppliesToSameRecentPackage() {
        assertTrue(isRecentAppIdCacheHit("com.example.app", "com.example.app", 200, 100))
        assertFalse(isRecentAppIdCacheHit("com.old.app", "com.new.app", 150, 100))
        assertFalse(isRecentAppIdCacheHit("com.example.app", "com.example.app", 201, 100))
    }
}

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = android.app.Application::class)
class A11yContextRootBudgetTest {
    @Test
    fun unresolvedExcludeRootNeverActsAndOnlyContentionReplaysTheEventOnce() = runBlocking {
        val source = AccessibilityNodeInfo.obtain().apply {
            packageName = "test.app"
            className = "android.widget.Button"
        }
        val root = AccessibilityNodeInfo.obtain().apply {
            packageName = "test.app"
            className = "android.widget.FrameLayout"
            setGeneratedTime()
        }
        try {
            val unavailableOutcomes = listOf(
                BoundedBlockingOutcome.Busy,
                BoundedBlockingOutcome.TimedOut,
                BoundedBlockingOutcome.Completed<AccessibilityNodeInfo>(null),
            )
            for (exclude in listOf("excludeMatches", "excludeAllMatches")) {
                for (unavailable in unavailableOutcomes) {
                    val rule = resolvedTestRules("[{matches:'*',$exclude:['[parent=null]']}]").single()
                    val event = SourceQueryEvent(1, source)
                    val queue = OwnedEventQueue<SourceQueryEvent>(8, SourceQueryEvent::sameAs, SourceQueryEvent::close)
                    val scope = RootAttemptBudgetScope()
                    var rootReads = 0
                    val readRoot: () -> BoundedBlockingOutcome<AccessibilityNodeInfo> = {
                        if (++rootReads == 1) unavailable else BoundedBlockingOutcome.Completed(root.setGeneratedTime())
                    }
                    val context = A11yContext(
                        getRoot = { error("unexpected unbounded root read") },
                        canReadRoot = scope::claimAttempt,
                        readRootOutcome = readRoot,
                    )
                    val scheduled = mutableListOf<Long>()
                    val results = mutableListOf<A11yContextQueryResult>()
                    var submitted = 0
                    queue.add(event)
                    runSourceQueryPass(queue, context, scope, listOf(rule), readRoot, scheduled, results) { _, _ -> submitted++ }

                    assertEquals(0, submitted)
                    assertEquals(1, rootReads)
                    assertEquals(null, results.single().node)
                    assertEquals(unavailable, results.single().rootReadOutcome)
                    assertFalse(results.single().rootAttemptBudgetExhausted)
                    if (unavailable is BoundedBlockingOutcome.Completed) {
                        // A completed absence is fail-closed, but not root-worker contention.
                        assertTrue(scheduled.isEmpty())
                        assertEquals(1, event.closes)
                    } else {
                        assertEquals(listOf(10L), scheduled)
                        assertEquals(0, event.closes)
                        // No new event arrives. The consumed source forces the scheduled
                        // replay to read a root, which now confirms the exclusion.
                        val replay = runSourceQueryPass(queue, context, scope, listOf(rule), readRoot, scheduled, results) { _, _ -> submitted++ }
                        assertEquals(listOf(event), replay)
                        assertEquals(2, event.sourceReads)
                        assertEquals(2, rootReads)
                        assertEquals(0, submitted)
                        assertEquals(null, results.last().rootReadOutcome)
                        assertFalse(event.budget.hasRemaining())
                        assertEquals(listOf(10L), scheduled)
                        assertEquals(1, event.closes)
                    }
                    assertTrue(queue.drain().isEmpty())
                    assertEquals(null, context.currentRule)
                    queue.close()
                }
            }
        } finally {
            source.recycle()
            root.recycle()
        }
    }

    @Test
    fun positiveTargetCannotBypassAnUnresolvedRootInTheProductionTraversal() {
        val target = AccessibilityNodeInfo.obtain()
        try {
            val rules = resolvedTestRules("[{matches:'*'}]")
            val unknownResults = listOf(
                A11yContextQueryResult(target, BoundedBlockingOutcome.Busy),
                A11yContextQueryResult(target, BoundedBlockingOutcome.TimedOut),
                A11yContextQueryResult(target, BoundedBlockingOutcome.Completed(null)),
                A11yContextQueryResult(target, null, rootAttemptBudgetExhausted = true),
            )
            var contentions = 0
            var rejectedBudgets = 0
            var actions = 0
            for (result in unknownResults) {
                forEachPriorityMatch(
                    rules = rules,
                    query = { result },
                    onRootContention = { contentions++ },
                    onRootBudgetExhausted = { rejectedBudgets++ },
                ) { _, _ -> actions++ }
            }
            assertEquals(2, contentions)
            assertEquals(1, rejectedBudgets)
            assertEquals(0, actions)
        } finally {
            target.recycle()
        }
    }

    @Test
    fun mixedSourceBatchRetainsOnlyTheFreshEventAndItsScheduledReplayCanAct() = runBlocking {
        val source = AccessibilityNodeInfo.obtain().apply {
            packageName = "test.app"
            className = "android.widget.Button"
        }
        val root = AccessibilityNodeInfo.obtain().apply {
            packageName = "test.app"
            className = "android.widget.FrameLayout"
            setGeneratedTime()
        }
        val queue = OwnedEventQueue<SourceQueryEvent>(8, SourceQueryEvent::sameAs, SourceQueryEvent::close)
        try {
            val exhausted = SourceQueryEvent(1, source)
            repeat(2) { assertTrue(claimRootReadAttempt(listOf(exhausted.budget))) }
            val fresh = SourceQueryEvent(2, source)
            val rules = resolvedTestRules("[{key:1,matches:'*',matchRoot:true,actionMaximum:1}]")
            val scope = RootAttemptBudgetScope()
            var rootReads = 0
            val readRoot: () -> BoundedBlockingOutcome<AccessibilityNodeInfo> = {
                rootReads++
                BoundedBlockingOutcome.Completed(root.setGeneratedTime())
            }
            val context = A11yContext(
                getRoot = { error("unexpected unbounded root read") },
                canReadRoot = scope::claimAttempt,
                readRootOutcome = readRoot,
            )
            val scheduled = mutableListOf<Long>()
            val results = mutableListOf<A11yContextQueryResult>()
            val submitted = mutableListOf<Int?>()
            val act: (ResolvedRule, AccessibilityNodeInfo) -> Unit = { rule, target -> runBlocking {
                assertTrue(target === root)
                val action = performRuleAction(rule, isCurrent = { true }, now = { 1000L }) {
                    submitted += rule.key
                    ActionResult("clickCenter", true)
                }
                assertTrue((action as RuleActionOutcome.Performed).result.result)
            } }
            queue.add(exhausted)
            queue.add(fresh)
            assertEquals(listOf(exhausted, fresh), runSourceQueryPass(queue, context, scope, rules, readRoot, scheduled, results, act))

            assertEquals(1, exhausted.sourceReads)
            assertEquals(1, fresh.sourceReads)
            assertEquals(0, rootReads)
            assertTrue(submitted.isEmpty())
            assertTrue(results.single().rootAttemptBudgetExhausted)
            assertEquals(null, results.single().rootReadOutcome)
            assertTrue(fresh.budget.hasRemaining())
            assertEquals(listOf(10L), scheduled)
            assertEquals(1, exhausted.closes)
            assertEquals(0, fresh.closes)

            // Only dispatch the recorded delayed retry. A's consumed source and
            // exhausted budget must not accompany B or suppress its root read.
            assertEquals(listOf(fresh), runSourceQueryPass(queue, context, scope, rules, readRoot, scheduled, results, act))
            assertEquals(1, rootReads)
            assertEquals(listOf(1), submitted)
            assertFalse(results.last().rootAttemptBudgetExhausted)
            assertEquals(1, exhausted.sourceReads)
            assertEquals(2, fresh.sourceReads)
            assertEquals(listOf(10L), scheduled)
            assertEquals(1, exhausted.closes)
            assertEquals(1, fresh.closes)
            assertTrue(queue.drain().isEmpty())
            assertFalse(claimRootReadAttempt(listOf(exhausted.budget)))
            assertTrue(claimRootReadAttempt(listOf(fresh.budget)))
            assertFalse(claimRootReadAttempt(listOf(fresh.budget)))
        } finally {
            queue.close()
            source.recycle()
            root.recycle()
        }
    }

    @Test
    fun admissionExpiryLeavesTheNextShortLivedRuleInTheSamePriorityPass() = runBlocking {
        val source = AccessibilityNodeInfo.obtain().apply {
            packageName = "test.app"
            className = "android.widget.Button"
        }
        try {
            val page = Any()
            val lease = Any()
            val settings = Any()
            val generation = MatchGeneration(settings, lease)
            // Expire during the locked preflight, or at the first direct/blocking submission.
            for ((expireAt, blocking) in listOf(1 to false, 2 to false, 2 to true)) {
                val rules = resolvedTestRules("""[
                  {key:1,matches:'*',matchTime:10,actionMaximum:1},
                  {key:2,matches:'*',matchTime:12,actionMaximum:1}
                ]""")
                rules.forEach { it.resetState(1_000L) }
                var now = 1_010L
                val checks = mutableListOf<Int?>()
                val submissions = mutableListOf<Int?>()
                val context = A11yContext(getRoot = { error("unexpected root read") })
                forEachPriorityMatch(
                    rules = rules,
                    query = { rule ->
                        assertEquals(RuleStatus.StatusOk, rule.statusAt(now))
                        context.queryRuleWithRootOutcome(rule, source)
                    },
                    onRootContention = { error("unexpected root contention") },
                ) { rule, target ->
                    assertTrue(target === source)
                    val admission = ActionAdmission(
                        gestureService = null, page = page, lease = lease,
                        currentPage = { page }, currentLease = { lease },
                        canSubmit = { generation.canSubmit(settings, true, lease) },
                        isRuleEligible = { rule.statusAt(now) == RuleStatus.StatusOk },
                        underLocks = { validate ->
                            checks += rule.key
                            if (checks.size == expireAt) now++
                            synchronized(page) { synchronized(lease, validate) }
                        },
                    )
                    val outcome = performRuleAction(rule, isCurrent = { true }, now = { now }) {
                        admission.performChecked {
                            val gate = currentActionAdmission()
                            val dispatch = { submissions += rule.key; true }
                            val result = if (blocking) gate.submitBlocking(dispatch) else gate.submit(dispatch)
                            ActionResult("clickCenter", result)
                        }
                    }
                    if (rule === rules.first()) {
                        assertEquals(RuleActionOutcome.SkipRule, outcome)
                        // Waiting for a trailing query would lose the second rule too.
                        assertEquals(RuleStatus.Status4, rules.last().statusAt(now + 200))
                        return@forEachPriorityMatch
                    }
                    assertTrue((outcome as RuleActionOutcome.Performed).result.result)
                }
                assertEquals(List(expireAt) { 1 } + listOf(2, 2), checks)
                assertEquals(listOf(2), submissions)
                assertEquals(RuleStatus.Status4, rules.first().statusAt(now))
                assertEquals(RuleStatus.Status1, rules.last().statusAt(now))
            }
        } finally {
            source.recycle()
        }
    }

    @Test
    fun contendedMatchRootQueuesRetryButNextRuleActsOnTheSameSourceInThisPass() = runBlocking {
        val source = AccessibilityNodeInfo.obtain().apply {
            packageName = "test.app"
            className = "android.widget.Button"
        }
        try {
            for (contention in listOf(BoundedBlockingOutcome.Busy, BoundedBlockingOutcome.TimedOut)) {
                val rules = resolvedTestRules("""[
                  {key:1,matches:'*',matchRoot:true},
                  {key:2,matches:'*',actionMaximum:1}
                ]""")
                val budget = RootAttemptBudget()
                val scope = RootAttemptBudgetScope()
                var reads = 0
                val context = A11yContext(
                    getRoot = { error("unexpected unbounded root read") },
                    canReadRoot = scope::claimAttempt,
                    readRootOutcome = { reads++; contention },
                )
                val event = OneShotRetry()
                val queue = OwnedEventQueue<OneShotRetry>(8, { _, _ -> true }) {}
                val retained = mutableSetOf<OneShotRetry>()
                val scheduled = mutableListOf<Long>()
                val submitted = mutableListOf<Int?>()
                forEachPriorityMatch(
                    rules = rules,
                    query = { rule ->
                        scope.withBudgets(listOf(budget)) { context.queryRuleWithRootOutcome(rule, source) }
                    },
                    onRootContention = { outcome ->
                        assertEquals(contention, outcome)
                        assertTrue(queue.requeueQueryRootRetry(
                            events = listOf(event),
                            retainedEvents = retained,
                            canMatch = { true },
                            claimRetry = { claimContextRootReadRetry(outcome, budget.hasRemaining(), it) },
                            schedule = { scheduled += it },
                        ))
                    },
                ) { rule, target ->
                    assertTrue(target === source)
                    assertEquals(listOf(10L), scheduled)
                    val action = performRuleAction(rule, isCurrent = { true }, now = { 1000L }) {
                        submitted += rule.key
                        ActionResult("clickCenter", true)
                    }
                    assertTrue((action as RuleActionOutcome.Performed).result.result)
                }
                assertEquals(listOf(2), submitted)
                assertEquals(1, reads)
                assertEquals(setOf(event), retained)
                assertEquals(listOf(event), queue.drain())
                assertFalse(event.claim())
            }
        } finally {
            source.recycle()
        }
    }

    @Test
    fun eventSourceMatchRootCannotBypassSharedEventRootBudget() = runBlocking {
        val budget = RootAttemptBudget(maxAttempts = 2)
        val budgets = listOf(budget)
        val providerCalls = AtomicInteger()
        val firstResolution: BoundedBlockingOutcome<String>? = runRootOutcomeOnceWithinEventBudget(budgets) {
            providerCalls.incrementAndGet()
            BoundedBlockingOutcome.TimedOut
        }
        val appIdFromRoot = firstResolution?.let { outcome ->
            eventAppIdFromRootOutcome(
                eventAppId = "com.event",
                outcome = outcome,
                readAppId = { it },
            )
        }
        val resolvedAppId = appIdFromRoot ?: "com.foreground"
        val rootUnavailable = firstResolution == null ||
            firstResolution == BoundedBlockingOutcome.Busy ||
            firstResolution == BoundedBlockingOutcome.TimedOut
        assertEquals("com.foreground", resolvedAppId)
        assertTrue(shouldReprocessEventAfterUnavailableRoot(rootUnavailable, "com.event", resolvedAppId))

        val replayResolution: BoundedBlockingOutcome<WindowRead>? =
            runRootOutcomeOnceWithinEventBudget(budgets) {
                providerCalls.incrementAndGet()
                BoundedBlockingOutcome.Completed(WindowRead(root = null, failure = null))
            }
        assertEquals(BoundedBlockingOutcome.TimedOut, firstResolution)
        assertEquals(BoundedBlockingOutcome.Completed(WindowRead(null, null)), replayResolution)

        // A non-null event source is used as the query node, so the query-root fallback is skipped.
        val eventSource = Any()
        var queryFallbackCalls = 0
        val queryNodeFromEventSource = useEventSourceOrReadRoot(eventSource) {
            queryFallbackCalls++
            Any()
        }
        assertTrue(queryNodeFromEventSource === eventSource)
        assertEquals(0, queryFallbackCalls)

        var contextRootReadRejected = false
        val scope = RootAttemptBudgetScope()
        val context = A11yContext(
            getRoot = { providerCalls.incrementAndGet(); null },
            canReadRoot = {
                scope.claimAttempt().also { if (!it) contextRootReadRejected = true }
            },
        )
        scope.withBudgets(budgets) {
            assertEquals(null, context.getMatchRoot())
        }
        assertTrue(contextRootReadRejected)
        assertEquals(2, providerCalls.get())
    }

    @Test
    fun eventSourceMatchRootTimeoutReplaysSameEventOnceAndCompletedNullDoesNotRetry() {
        val eventSource = AccessibilityNodeInfo.obtain()
        try {
            var fallbackCalls = 0
            val eventQueryNode = useEventSourceOrReadRoot(eventSource) {
                fallbackCalls++
                null
            } ?: error("event source unexpectedly missing")
            assertTrue(eventQueryNode === eventSource)

            val rule = resolvedTestRules("[{matches:'*',matchRoot:true}]").single()
            val budget = RootAttemptBudget(maxAttempts = 2)
            val budgets = listOf(budget)
            val scope = RootAttemptBudgetScope()
            val rootReadCalls = AtomicInteger()
            val fallbackProviderCalls = AtomicInteger()
            val context = A11yContext(
                getRoot = { fallbackProviderCalls.incrementAndGet(); null },
                canReadRoot = { scope.claimAttempt() },
                readRootOutcome = {
                    when (rootReadCalls.incrementAndGet()) {
                        1 -> BoundedBlockingOutcome.TimedOut
                        2 -> BoundedBlockingOutcome.Completed(null)
                        else -> error("unexpected third matchRoot read")
                    }
                },
            )

            val firstResult = scope.withBudgets(budgets) {
                context.queryRuleWithRootOutcome(rule, eventQueryNode)
            }
            assertEquals(BoundedBlockingOutcome.TimedOut, firstResult.rootReadOutcome)
            val retry = OneShotRetry()
            val pendingEvents = mutableListOf<AccessibilityNodeInfo>()
            if (claimContextRootReadRetry(firstResult.rootReadOutcome, budget.hasRemaining(), retry)) {
                pendingEvents.add(eventSource)
            }
            assertEquals(1, pendingEvents.size)
            assertTrue(pendingEvents.single() === eventSource)
            assertFalse(claimContextRootReadRetry(firstResult.rootReadOutcome, budget.hasRemaining(), retry))

            val replayEvent = pendingEvents.removeAt(0)
            val replayNode = useEventSourceOrReadRoot(replayEvent) {
                fallbackCalls++
                null
            } ?: error("replayed event source unexpectedly missing")
            assertTrue(replayNode === eventSource)
            val replayResult = scope.withBudgets(budgets) {
                context.queryRuleWithRootOutcome(rule, replayNode)
            }
            val completedNull = replayResult.rootReadOutcome as? BoundedBlockingOutcome.Completed<*>
            assertTrue(completedNull != null)
            assertEquals(null, completedNull?.value)
            assertFalse(claimContextRootReadRetry(replayResult.rootReadOutcome, true, OneShotRetry()))
            assertTrue(pendingEvents.isEmpty())
            assertFalse(budget.hasRemaining())
            assertEquals(2, rootReadCalls.get())
            assertEquals(0, fallbackProviderCalls.get())
            assertEquals(0, fallbackCalls)
        } finally {
            eventSource.recycle()
        }
    }

    private class SourceQueryEvent(val id: Int, private var source: AccessibilityNodeInfo?) {
        private val appId = source?.packageName?.toString()
        private val className = source?.className?.toString()
        val budget = RootAttemptBudget()
        val retry = OneShotRetry()
        var sourceReads = 0
        var closes = 0

        fun sameAs(other: SourceQueryEvent): Boolean =
            appId == other.appId && className == other.className

        fun readSource(): AccessibilityNodeInfo? {
            sourceReads++
            return source.also { source = null }
        }

        fun close() { closes++ }
    }

    /** Uses the same source selection, budget scope, traversal and owned retry queue as queryAction. */
    private suspend fun runSourceQueryPass(
        queue: OwnedEventQueue<SourceQueryEvent>,
        context: A11yContext,
        scope: RootAttemptBudgetScope,
        rules: List<ResolvedRule>,
        readRoot: () -> BoundedBlockingOutcome<AccessibilityNodeInfo>,
        scheduled: MutableList<Long>,
        results: MutableList<A11yContextQueryResult>,
        onMatch: (ResolvedRule, AccessibilityNodeInfo) -> Unit,
    ): List<SourceQueryEvent> {
        val batch = queue.drain()
        val retained = mutableSetOf<SourceQueryEvent>()
        fun requeue(claim: (SourceQueryEvent) -> Boolean) = queue.requeueQueryRootRetry(
            events = batch,
            retainedEvents = retained,
            canMatch = { true },
            claimRetry = claim,
            schedule = { scheduled += it },
        )
        try {
            val source = readQueryEventSource(
                events = batch,
                sameAs = SourceQueryEvent::sameAs,
                readSource = { it.readSource() },
                release = { error("test sources unexpectedly disagreed") },
            )
            val budgets = batch.map { it.budget }
            val rootOutcome = if (source == null) runRootOutcomeWithinEventBudget(
                attemptBudgets = budgets,
                runAttempt = { readRoot() },
                retryCompleted = { it == null },
                retryDelayMillis = 0,
            ) else null
            val queryNode = source ?: rootOutcome?.valueOrNull()?.also { context.rootCache.value = it }
            if (queryNode == null) {
                if (rootOutcome == null || rootOutcome.valueOrNull() == null) {
                    requeue { it.budget.hasRemaining() && it.retry.claim() }
                }
                return batch
            }
            forEachPriorityMatch(
                rules = rules,
                query = { rule ->
                    scope.withBudgets(budgets) { context.queryRuleWithRootOutcome(rule, queryNode) }.also { results += it }
                },
                onRootContention = { outcome ->
                    requeue { claimContextRootReadRetry(outcome, it.budget.hasRemaining(), it.retry) }
                },
                onRootBudgetExhausted = {
                    requeue { it.budget.hasRemaining() && it.retry.claim() }
                },
                onMatch = onMatch,
            )
            return batch
        } finally {
            batch.filterNot { it in retained }.forEach(SourceQueryEvent::close)
        }
    }
}
