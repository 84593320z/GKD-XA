package li.gkd.app.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExposeCommandDispatchTest {
    @Test
    fun failedForegroundPromotionStopsBeforeTokenRuntimeAndDispatch() = runBlocking {
        val promotionSucceeded = promoteExposeServiceIfNeeded(false) { false }
        var tokenChecks = 0
        var readinessChecks = 0
        var dispatchCalls = 0

        val result = dispatchQueuedExposeCommand(
            queue = ExposeCommandQueue(),
            requireForegroundPromoted = { promotionSucceeded },
            isTokenValid = { tokenChecks += 1; true },
            awaitRuntimeReady = { readinessChecks += 1; ExposeRuntimeWaitResult.READY },
            dispatch = { dispatchCalls += 1 },
        )

        assertEquals(ExposeCommandDispatchResult.PROMOTION_FAILED, result)
        assertEquals(0, tokenChecks)
        assertEquals(0, readinessChecks)
        assertEquals(0, dispatchCalls)
        assertEquals(0L, exposeServiceCleanupDelayMillis(result))
    }

    @Test
    fun failedStartDoesNotQueueAndNextStartRetriesPromotion() = runBlocking {
        var foregroundPromoted = false
        var promotionAttempts = 0
        val firstStartPromoted = promoteExposeServiceIfNeeded(foregroundPromoted) {
            promotionAttempts += 1
            false
        }
        foregroundPromoted = firstStartPromoted
        val secondStartPromoted = promoteExposeServiceIfNeeded(foregroundPromoted) {
            promotionAttempts += 1
            true
        }
        foregroundPromoted = secondStartPromoted

        val queue = ExposeCommandQueue()
        var firstTokenChecks = 0
        var dispatchCalls = 0
        val firstResult = dispatchQueuedExposeCommand(
            queue = queue,
            requireForegroundPromoted = { firstStartPromoted },
            isTokenValid = { firstTokenChecks += 1; true },
            awaitRuntimeReady = { ExposeRuntimeWaitResult.READY },
            dispatch = { dispatchCalls += 1 },
        )
        val secondResult = dispatchQueuedExposeCommand(
            queue = queue,
            requireForegroundPromoted = { secondStartPromoted },
            isTokenValid = { true },
            awaitRuntimeReady = { ExposeRuntimeWaitResult.READY },
            dispatch = { dispatchCalls += 1 },
        )

        assertEquals(2, promotionAttempts)
        assertEquals(true, foregroundPromoted)
        assertEquals(ExposeCommandDispatchResult.PROMOTION_FAILED, firstResult)
        assertEquals(0, firstTokenChecks)
        assertEquals(ExposeCommandDispatchResult.DISPATCHED, secondResult)
        assertEquals(1, dispatchCalls)
    }

    @Test
    fun delayedInvalidTokenValidationCannotBeOvertakenByAuthenticatedCommand() = runBlocking {
        val queue = ExposeCommandQueue()
        val invalidCheckStarted = CompletableDeferred<Unit>()
        val releaseInvalidCheck = CompletableDeferred<Boolean>()
        val authenticatedAttempted = CompletableDeferred<Unit>()
        var authenticatedTokenChecks = 0
        var invalidReadinessChecks = 0
        val events = mutableListOf<String>()

        val invalid = async {
            dispatchQueuedExposeCommand(
                queue = queue,
                requireForegroundPromoted = { true },
                isTokenValid = {
                    invalidCheckStarted.complete(Unit)
                    releaseInvalidCheck.await()
                },
                awaitRuntimeReady = { invalidReadinessChecks += 1; ExposeRuntimeWaitResult.READY },
                dispatch = { events += "invalid" },
            )
        }
        invalidCheckStarted.await()
        val authenticated = async {
            authenticatedAttempted.complete(Unit)
            dispatchQueuedExposeCommand(
                queue = queue,
                requireForegroundPromoted = { true },
                isTokenValid = { authenticatedTokenChecks += 1; true },
                awaitRuntimeReady = { ExposeRuntimeWaitResult.READY },
                dispatch = { events += "authenticated" },
            )
        }
        authenticatedAttempted.await()
        yield()

        assertEquals(0, authenticatedTokenChecks)
        assertEquals(emptyList<String>(), events)
        releaseInvalidCheck.complete(false)

        assertEquals(ExposeCommandDispatchResult.REJECTED, invalid.await())
        assertEquals(0, invalidReadinessChecks)
        assertEquals(ExposeCommandDispatchResult.DISPATCHED, authenticated.await())
        assertEquals(2, authenticatedTokenChecks)
        assertEquals(listOf("authenticated"), events)
    }

    @Test
    fun resetDuringStartupRejectsWaitingCommandAndAllowsNextStart() = runBlocking {
        val queue = ExposeCommandQueue()
        val started = CompletableDeferred<Unit>()
        val ready = CompletableDeferred<ExposeRuntimeWaitResult>()
        var current = 1
        val dispatched = mutableListOf<Int>()
        suspend fun issue(generation: Int) = dispatchQueuedExposeCommand(
            queue = queue,
            requireForegroundPromoted = { true },
            isTokenValid = { generation == current },
            awaitRuntimeReady = { started.complete(Unit); ready.await() },
            dispatch = { dispatched += generation },
        )

        val waiting = async { issue(1) }
        started.await()
        current = 2
        val next = async { issue(2) }
        ready.complete(ExposeRuntimeWaitResult.READY)
        assertEquals(ExposeCommandDispatchResult.REJECTED, waiting.await())
        assertEquals(ExposeCommandDispatchResult.DISPATCHED, next.await())
        assertEquals(listOf(2), dispatched)
    }

    @Test
    fun authenticatedColdStartWaitsBeyondStartTimeoutAndPreservesFifoOrder() = runBlocking {
        val queue = ExposeCommandQueue()
        val readinessStarted = CompletableDeferred<Unit>()
        val releaseReadiness = CompletableDeferred<ExposeRuntimeWaitResult>()
        val secondAttempted = CompletableDeferred<Unit>()
        var secondTokenChecks = 0
        val events = mutableListOf<String>()

        val first = async {
            dispatchQueuedExposeCommand(
                queue = queue,
                requireForegroundPromoted = { true },
                isTokenValid = { true },
                awaitRuntimeReady = {
                    readinessStarted.complete(Unit)
                    releaseReadiness.await()
                },
                dispatch = { events += "first" },
            )
        }
        readinessStarted.await()
        val second = async {
            secondAttempted.complete(Unit)
            dispatchQueuedExposeCommand(
                queue = queue,
                requireForegroundPromoted = { true },
                isTokenValid = { secondTokenChecks += 1; true },
                awaitRuntimeReady = { ExposeRuntimeWaitResult.READY },
                dispatch = { events += "second" },
            )
        }
        secondAttempted.await()

        delay(li.gkd.app.App.START_WAIT_TIME + 100L)
        assertEquals(false, first.isCompleted)
        assertEquals(false, second.isCompleted)
        assertEquals(0, secondTokenChecks)
        assertEquals(emptyList<String>(), events)

        releaseReadiness.complete(ExposeRuntimeWaitResult.READY)
        assertEquals(ExposeCommandDispatchResult.DISPATCHED, first.await())
        assertEquals(ExposeCommandDispatchResult.DISPATCHED, second.await())
        assertEquals(listOf("first", "second"), events)
    }

    @Test
    fun neverTerminalRuntimeTimesOutCleansPendingStartAndReleasesFifo() = runBlocking {
        val queue = ExposeCommandQueue()
        val neverReady = CompletableDeferred<Unit>()
        val neverStartupFailure = CompletableDeferred<Unit>()
        var pendingStartCount = 1
        var latestStartId = 31
        var stoppedStartId = 0
        var demoted = false
        val cleanupEvents = mutableListOf<String>()
        var result: ExposeCommandDispatchResult? = null

        try {
            result = dispatchQueuedExposeCommand(
                queue = queue,
                requireForegroundPromoted = { true },
                isTokenValid = { true },
                awaitRuntimeReady = {
                    awaitExposeRuntimeReadyOrStartupFailure(
                        timeoutMillis = 25L,
                        awaitRuntimeReady = { neverReady.await() },
                        awaitStartupFailure = { neverStartupFailure.await() },
                    )
                },
                dispatch = {},
            )
        } finally {
            pendingStartCount--
            if (pendingStartCount == 0) {
                cleanupExposeService(
                    cleanupStartId = latestStartId,
                    canCleanup = { pendingStartCount == 0 },
                    demote = {
                        cleanupEvents += "stopForeground"
                        demoted = true
                    },
                    stopSelf = { id ->
                        cleanupEvents += "stopSelfResult:$id"
                        stoppedStartId = id
                        true
                    },
                    rePromote = {},
                )
            }
        }

        assertEquals(ExposeCommandDispatchResult.STARTUP_TIMEOUT, result)
        assertEquals(0, pendingStartCount)
        assertEquals(0L, exposeServiceCleanupDelayMillis(result))
        assertEquals(latestStartId, stoppedStartId)
        assertEquals(true, demoted)
        assertEquals(listOf("stopForeground", "stopSelfResult:$latestStartId"), cleanupEvents)

        var retries = 0
        val retry = withTimeout(1_000L) {
            dispatchQueuedExposeCommand(
                queue = queue,
                requireForegroundPromoted = { true },
                isTokenValid = { true },
                awaitRuntimeReady = { ExposeRuntimeWaitResult.READY },
                dispatch = { retries += 1 },
            )
        }
        assertEquals(ExposeCommandDispatchResult.DISPATCHED, retry)
        assertEquals(1, retries)
    }

    @Test
    fun startupFailureSignalCancelsReadinessWaitAndSkipsDispatch() = runBlocking {
        val readinessStarted = CompletableDeferred<Unit>()
        val startupFailureWaitStarted = CompletableDeferred<Unit>()
        val startupFailure = CompletableDeferred<Unit>()
        val readinessCancelled = CompletableDeferred<Unit>()
        var dispatchCalls = 0

        val waiting = async {
            dispatchQueuedExposeCommand(
                queue = ExposeCommandQueue(),
                requireForegroundPromoted = { true },
                isTokenValid = { true },
                awaitRuntimeReady = {
                    awaitExposeRuntimeReadyOrStartupFailure(
                        timeoutMillis = 1_000L,
                        awaitRuntimeReady = {
                            readinessStarted.complete(Unit)
                            try {
                                CompletableDeferred<Unit>().await()
                            } finally {
                                readinessCancelled.complete(Unit)
                            }
                        },
                        awaitStartupFailure = {
                            startupFailureWaitStarted.complete(Unit)
                            startupFailure.await()
                        },
                    )
                },
                dispatch = { dispatchCalls += 1 },
            )
        }
        readinessStarted.await()
        startupFailureWaitStarted.await()
        startupFailure.complete(Unit)

        assertEquals(ExposeCommandDispatchResult.STARTUP_FAILED, waiting.await())
        readinessCancelled.await()
        assertEquals(0, dispatchCalls)
    }

    @Test
    fun cancellationWhileWaitingReadinessCancelsWaitersAndReleasesFifo() = runBlocking {
        val queue = ExposeCommandQueue()
        val readinessStarted = CompletableDeferred<Unit>()
        val startupFailureWaitStarted = CompletableDeferred<Unit>()
        val neverReady = CompletableDeferred<Unit>()
        val neverStartupFailure = CompletableDeferred<Unit>()
        val readinessCancelled = CompletableDeferred<Unit>()
        val startupFailureCancelled = CompletableDeferred<Unit>()
        var dispatchCalls = 0

        val waiting = async {
            dispatchQueuedExposeCommand(
                queue = queue,
                requireForegroundPromoted = { true },
                isTokenValid = { true },
                awaitRuntimeReady = {
                    awaitExposeRuntimeReadyOrStartupFailure(
                        timeoutMillis = 60_000L,
                        awaitRuntimeReady = {
                            readinessStarted.complete(Unit)
                            try {
                                neverReady.await()
                            } finally {
                                readinessCancelled.complete(Unit)
                            }
                        },
                        awaitStartupFailure = {
                            startupFailureWaitStarted.complete(Unit)
                            try {
                                neverStartupFailure.await()
                            } finally {
                                startupFailureCancelled.complete(Unit)
                            }
                        },
                    )
                },
                dispatch = { dispatchCalls += 1 },
            )
        }
        readinessStarted.await()
        startupFailureWaitStarted.await()
        waiting.cancelAndJoin()
        readinessCancelled.await()
        startupFailureCancelled.await()

        assertTrue(waiting.isCancelled)
        assertEquals(0, dispatchCalls)
        val retry = dispatchQueuedExposeCommand(
            queue = queue,
            requireForegroundPromoted = { true },
            isTokenValid = { true },
            awaitRuntimeReady = { ExposeRuntimeWaitResult.READY },
            dispatch = { dispatchCalls += 1 },
        )
        assertEquals(ExposeCommandDispatchResult.DISPATCHED, retry)
        assertEquals(1, dispatchCalls)
    }

    @Test
    fun destroyingServiceCancelsPendingCommandAndDoesNotQueueCleanup() = runBlocking {
        val lifecycle = ExposeServiceCommandLifecycle(this)
        val readinessStarted = CompletableDeferred<Unit>()
        val releaseReadiness = CompletableDeferred<ExposeRuntimeWaitResult>()
        val readinessCancelled = CompletableDeferred<Unit>()
        var pendingStartCount = 1
        var cleanupPending = false
        var dispatchCalls = 0

        val waiter = lifecycle.scope.launch {
            try {
                dispatchQueuedExposeCommand(
                    queue = ExposeCommandQueue(),
                    requireForegroundPromoted = { true },
                    isTokenValid = { true },
                    awaitRuntimeReady = {
                        readinessStarted.complete(Unit)
                        try {
                            releaseReadiness.await()
                        } finally {
                            readinessCancelled.complete(Unit)
                        }
                    },
                    isServiceActive = { lifecycle.isActive },
                    dispatch = { dispatchCalls += 1 },
                )
            } finally {
                pendingStartCount--
                cleanupPending = shouldScheduleExposeServiceCleanup(pendingStartCount, lifecycle.isActive)
            }
        }
        readinessStarted.await()

        lifecycle.destroy()
        waiter.join()
        readinessCancelled.await()
        releaseReadiness.complete(ExposeRuntimeWaitResult.READY)

        assertTrue(waiter.isCancelled)
        assertEquals(0, pendingStartCount)
        assertEquals(false, cleanupPending)
        assertEquals(0, dispatchCalls)
    }

    @Test
    fun serviceBecomingInactiveWhileWaitingPreventsLateDispatch() = runBlocking {
        val readinessStarted = CompletableDeferred<Unit>()
        val releaseReadiness = CompletableDeferred<ExposeRuntimeWaitResult>()
        var serviceActive = true
        var dispatchCalls = 0

        val waiting = async {
            dispatchQueuedExposeCommand(
                queue = ExposeCommandQueue(),
                requireForegroundPromoted = { true },
                isTokenValid = { true },
                awaitRuntimeReady = {
                    readinessStarted.complete(Unit)
                    releaseReadiness.await()
                },
                isServiceActive = { serviceActive },
                dispatch = { dispatchCalls += 1 },
            )
        }
        readinessStarted.await()
        serviceActive = false
        releaseReadiness.complete(ExposeRuntimeWaitResult.READY)

        assertEquals(ExposeCommandDispatchResult.SERVICE_STOPPED, waiting.await())
        assertEquals(0, dispatchCalls)
        assertEquals(0L, exposeServiceCleanupDelayMillis(ExposeCommandDispatchResult.SERVICE_STOPPED))
    }

    @Test
    fun terminalStartupFailureExitsQueueWithImmediateCleanup() = runBlocking {
        var dispatchCalls = 0
        val result = dispatchQueuedExposeCommand(
            queue = ExposeCommandQueue(),
            requireForegroundPromoted = { true },
            isTokenValid = { true },
            awaitRuntimeReady = { ExposeRuntimeWaitResult.STARTUP_FAILED },
            isRecoveryBlocked = { false },
            dispatch = { dispatchCalls += 1 },
        )

        assertEquals(ExposeCommandDispatchResult.STARTUP_FAILED, result)
        assertEquals(0, dispatchCalls)
        assertEquals(0L, exposeServiceCleanupDelayMillis(result))
    }

    @Test
    fun recoveryBlockedIsDistinctAndDoesNotWaitForRuntime() = runBlocking {
        var readinessCalls = 0
        var dispatchCalls = 0
        val result = dispatchQueuedExposeCommand(
            queue = ExposeCommandQueue(),
            requireForegroundPromoted = { true },
            isTokenValid = { true },
            awaitRuntimeReady = { readinessCalls += 1; ExposeRuntimeWaitResult.READY },
            isRecoveryBlocked = { true },
            dispatch = { dispatchCalls += 1 },
        )

        assertEquals(ExposeCommandDispatchResult.RECOVERY_BLOCKED, result)
        assertEquals(0, readinessCalls)
        assertEquals(0, dispatchCalls)
        assertEquals(1_000L, exposeServiceCleanupDelayMillis(result))
    }

    @Test
    fun serviceNotificationChannelIsCreatedBeforePromotionOnlyWhenMissing() {
        var channelExists = false
        val events = mutableListOf<String>()
        val promoted = promoteExposeServiceIfNeeded(
            foregroundPromoted = false,
            ensureNotificationChannel = {
                ensureExposeServiceNotificationChannel(
                    channelExists = { events += "check-channel"; channelExists },
                    createChannel = { events += "create-channel"; channelExists = true },
                )
            },
            promote = { events += "promote"; true },
        )

        assertEquals(true, promoted)
        assertEquals(listOf("check-channel", "create-channel", "promote"), events)
        ensureExposeServiceNotificationChannel(
            channelExists = { true },
            createChannel = { events += "unexpected-recreate" },
        )
        assertEquals(listOf("check-channel", "create-channel", "promote"), events)
    }

    @Test
    fun cancellingQueuedWorkReleasesQueueForRetry() = runBlocking {
        val queue = ExposeCommandQueue()
        val firstStarted = CompletableDeferred<Unit>()
        val holdFirst = CompletableDeferred<Unit>()
        val waiterStarted = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()

        val first = launch {
            queue.run {
                firstStarted.complete(Unit)
                holdFirst.await()
                events += "first"
            }
        }
        firstStarted.await()
        val cancelledWaiter = launch {
            waiterStarted.complete(Unit)
            queue.run { events += "cancelled" }
        }
        waiterStarted.await()
        yield()
        cancelledWaiter.cancelAndJoin()
        first.cancelAndJoin()

        val retry = withTimeout(1_000) { queue.run { events += "retry"; true } }
        assertEquals(true, retry)
        assertEquals(listOf("retry"), events)
    }

    @Test
    fun queuedCommandsRunInArrivalOrderWhenTheFirstSuspends() = runBlocking {
        val queue = ExposeCommandQueue()
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()

        val first = launch {
            queue.run {
                events += "first-start"
                firstStarted.complete(Unit)
                releaseFirst.await()
                events += "first-finish"
            }
        }
        firstStarted.await()
        val second = launch { queue.run { events += "second" } }
        yield()

        assertEquals(listOf("first-start"), events)
        releaseFirst.complete(Unit)
        first.join()
        second.join()
        assertEquals(listOf("first-start", "first-finish", "second"), events)
    }

    @Test
    fun cleanupKeepsForegroundWhenNewStartIsAcceptedBeforeLocalDelivery() {
        val cleanupStartId = 17
        val acceptedSystemStartId = 18
        var latestStartId = cleanupStartId
        var pendingStartCount = 0
        var foregroundPromoted = true
        val events = mutableListOf<String>()

        val cleanedUp = cleanupExposeService(
            cleanupStartId = cleanupStartId,
            canCleanup = { pendingStartCount == 0 && latestStartId == cleanupStartId },
            demote = {
                events += "stopForeground"
                foregroundPromoted = false
            },
            stopSelf = { requestedStartId ->
                events += "stopSelfResult:$requestedStartId"
                requestedStartId == acceptedSystemStartId
            },
            rePromote = {
                events += "startForeground"
                foregroundPromoted = true
            },
        )

        assertEquals(false, cleanedUp)
        assertEquals(listOf("stopForeground", "stopSelfResult:$cleanupStartId", "startForeground"), events)
        assertEquals(cleanupStartId, latestStartId)
        assertEquals(0, pendingStartCount)
        assertEquals(true, foregroundPromoted)
    }

    @Test
    fun scheduledCleanupIsSuppressedAfterServiceDestroy() {
        val serviceActive = false // The delayed main-thread callback runs after onDestroy().
        val pendingStartCount = 0
        val latestStartId = 23
        val cleanupStartId = latestStartId
        val events = mutableListOf<String>()

        val cleanedUp = cleanupExposeService(
            cleanupStartId = cleanupStartId,
            canCleanup = {
                shouldCleanupExposeService(
                    pendingStartCount = pendingStartCount,
                    latestStartId = latestStartId,
                    cleanupStartId = cleanupStartId,
                    serviceActive = serviceActive,
                )
            },
            demote = { events += "stopForeground" },
            stopSelf = { events += "stopSelfResult:$it"; true },
            rePromote = { events += "startForeground" },
        )

        assertEquals(false, cleanedUp)
        assertEquals(emptyList<String>(), events)
        assertEquals(0, pendingStartCount)
        assertEquals(cleanupStartId, latestStartId)
    }

    @Test
    fun deliveredStartPromotesAgainAfterSuccessfulCleanup() {
        var foregroundPromoted = true
        val events = mutableListOf<String>()

        val cleanedUp = cleanupExposeService(
            cleanupStartId = 21,
            canCleanup = { true },
            demote = {
                events += "stopForeground"
                foregroundPromoted = false
            },
            stopSelf = { startId ->
                events += "stopSelfResult:$startId"
                true
            },
            rePromote = { events += "unexpected-repromotion" },
        )
        assertEquals(true, cleanedUp)
        assertEquals(false, foregroundPromoted)

        foregroundPromoted = promoteExposeServiceIfNeeded(foregroundPromoted) {
            events += "startForeground"
            true
        }

        assertEquals(listOf("stopForeground", "stopSelfResult:21", "startForeground"), events)
        assertEquals(true, foregroundPromoted)
    }

    @Test
    fun foregroundPromotionIsCheckedBeforeInvalidTokenRejectionAndCleanupIsImmediate() = runBlocking {
        val foregroundPromoted = true // onCreate promotes before the command gate runs
        val steps = mutableListOf<String>()
        var readinessCalls = 0
        var dispatchCalls = 0

        val rejectedResult = dispatchQueuedExposeCommand(
            queue = ExposeCommandQueue(),
            requireForegroundPromoted = {
                steps += "foreground"
                foregroundPromoted
            },
            isTokenValid = {
                steps += "token"
                false
            },
            awaitRuntimeReady = {
                readinessCalls += 1
                ExposeRuntimeWaitResult.READY
            },
            dispatch = { dispatchCalls += 1 },
        )

        assertEquals(ExposeCommandDispatchResult.REJECTED, rejectedResult)
        assertEquals(listOf("foreground", "token"), steps)
        assertEquals(0, readinessCalls)
        assertEquals(0, dispatchCalls)
        assertEquals(0L, exposeServiceCleanupDelayMillis(rejectedResult))
    }

    @Test
    fun invalidTokenIsRejectedBeforeReadinessOrDispatch() = runBlocking {
        var readinessCalls = 0
        var dispatchCalls = 0

        val result = dispatchQueuedExposeCommand(
            queue = ExposeCommandQueue(),
            requireForegroundPromoted = { true },
            isTokenValid = { false },
            awaitRuntimeReady = {
                readinessCalls += 1
                ExposeRuntimeWaitResult.READY
            },
            dispatch = { dispatchCalls += 1 },
        )

        assertEquals(ExposeCommandDispatchResult.REJECTED, result)
        assertEquals(0, readinessCalls)
        assertEquals(0, dispatchCalls)
    }

    @Test
    fun recoveryStartingDuringFinalCheckPreventsDispatch() = runBlocking {
        var dispatchCalls = 0
        var checks = 0
        var blocked = false

        val result = dispatchQueuedExposeCommand(
            queue = ExposeCommandQueue(),
            requireForegroundPromoted = { true },
            isTokenValid = { if (++checks == 2) blocked = true; true },
            awaitRuntimeReady = { ExposeRuntimeWaitResult.READY },
            isRecoveryBlocked = { blocked },
            dispatch = { dispatchCalls += 1 },
        )

        assertEquals(ExposeCommandDispatchResult.RECOVERY_BLOCKED, result)
        assertEquals(0, dispatchCalls)
        assertEquals(1_000L, exposeServiceCleanupDelayMillis(result))
    }

    @Test
    fun validTokenWaitsForRuntimeBeforeDispatching() = runBlocking {
        val steps = mutableListOf<String>()

        val result = dispatchQueuedExposeCommand(
            queue = ExposeCommandQueue(),
            requireForegroundPromoted = { true },
            isTokenValid = {
                steps += "token"
                true
            },
            awaitRuntimeReady = {
                steps += "runtime"
                ExposeRuntimeWaitResult.READY
            },
            dispatch = { steps += "dispatch" },
        )

        assertEquals(ExposeCommandDispatchResult.DISPATCHED, result)
        assertEquals(listOf("token", "runtime", "token", "dispatch"), steps)
        assertEquals(1_000L, exposeServiceCleanupDelayMillis(result))
    }
}
