package li.gkd.app.a11y

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import li.gkd.app.data.ActionPerformer
import li.gkd.app.data.ActionResult
import li.gkd.app.data.GkdAction
import li.gkd.app.data.RpcError
import li.gkd.app.domain.rule.BoundedBlockingOutcome
import li.gkd.app.priv.AutomationService
import li.gkd.app.priv.CrashRecovery
import li.gkd.app.priv.privilegeContextFlow
import li.gkd.app.priv.uiAutomationFlow
import li.gkd.app.service.A11yService
import li.gkd.app.service.AutomatorServiceHandoff
import li.gkd.app.service.currentAppBlocked
import li.gkd.app.service.currentAppUseA11y
import li.gkd.app.text.UiStrings
import li.gkd.app.util.AutomatorModeOption
import li.gkd.app.util.runMainPost
import li.gkd.selector.MatchOptions
import li.gkd.selector.Selector
import li.gkd.selector.SelectorCompileResult
import li.gkd.selector.SelectorTypeResult
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Rejection always stops this attempt and its fallbacks. Only an untouched rule can be skipped. */
internal class ActionRejected(val canSkipRule: Boolean = false) : Exception()

internal class ActionAdmission(
    val gestureService: A11yService?,
    private val page: Any,
    private val lease: Any,
    private val currentPage: () -> Any,
    private val currentLease: () -> Any?,
    private val canSubmit: () -> Boolean,
    private val isRuleEligible: () -> Boolean = { true },
    private val underLocks: (() -> Boolean) -> Boolean,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ActionAdmission>

    // One admission per attempt. A false return from a dispatched command does not undo it.
    // Read and written only under the page and handoff locks.
    private var submissionStarted = false

    /** Capture the caller (including the gesture timeout), then check it *after* acquiring both locks. */
    private suspend fun admit(submitting: Boolean, dispatch: () -> Boolean = { true }): Boolean {
        val caller = currentCoroutineContext()
        return underLocks {
            caller.ensureActive()
            if (currentPage() !== page || currentLease() !== lease) throw ActionRejected()
            val eligible = isRuleEligible()
            // Recheck the query generation and window even when the rule has just expired.
            if (!canSubmit()) throw ActionRejected()
            caller.ensureActive()
            if (!eligible) throw ActionRejected(canSkipRule = !submissionStarted)
            if (submitting) submissionStarted = true
            dispatch()
        }
    }

    suspend fun submit(dispatch: () -> Boolean): Boolean = admit(submitting = true, dispatch = dispatch)

    suspend fun checkCurrent() {
        admit(submitting = false)
    }

    suspend fun performChecked(perform: suspend () -> ActionResult): ActionResult = withContext(this) {
        checkCurrent()
        perform()
    }

    /**
     * Accept the attempt under the same locks, but never wait for a blocking input command
     * there. After admission it is in flight: no suspension, queue or second dispatch here.
     * In particular, a failed command must acquire a fresh admission for any fallback.
     */
    suspend fun submitBlocking(dispatch: () -> Boolean): Boolean {
        admit(submitting = true)
        return dispatch()
    }
}

internal suspend fun currentActionAdmission(): ActionAdmission {
    val context = currentCoroutineContext()
    context.ensureActive()
    return context[ActionAdmission] ?: throw ActionRejected()
}

internal suspend fun performRpcAction(
    admission: ActionAdmission,
    perform: suspend () -> ActionResult,
): ActionResult = try {
    admission.performChecked(perform)
} catch (_: ActionRejected) {
    throw RpcError(UiStrings.screen_nodes_unavailable)
}

// A busy slot has not started a read. A timeout already spent the IPC budget.
internal suspend fun <T : Any> requireActionRoot(read: suspend () -> BoundedBlockingOutcome<T>): T {
    val outcome = runRootOutcomeWithOneRetry(runAttempt = read)
    currentCoroutineContext().ensureActive()
    return when (outcome) {
        is BoundedBlockingOutcome.Completed -> outcome.value ?: throw RpcError(UiStrings.screen_nodes_unavailable)
        BoundedBlockingOutcome.Busy -> throw RpcError(UiStrings.screen_nodes_busy)
        BoundedBlockingOutcome.TimedOut -> throw RpcError(UiStrings.screen_nodes_timeout)
    }
}

object A11yRuntime {
    private val handoff = AutomatorServiceHandoff<A11yCommonImpl>()

    val service: A11yCommonImpl?
        get() = handoff.current?.service?.takeIf(::isLive)

    internal fun generation(service: A11yCommonImpl): Any? =
        handoff.current?.takeIf { it.service === service && isLive(service) }

    fun isEffective(service: A11yCommonImpl): Boolean = generation(service) != null

    private fun otherService(service: A11yCommonImpl): A11yCommonImpl? = when (service.mode) {
        AutomatorModeOption.A11yMode -> uiAutomationFlow.value
        AutomatorModeOption.AutomationMode -> A11yService.instance
    }

    private fun isLive(service: A11yCommonImpl): Boolean = when (service) {
        is AutomationService -> uiAutomationFlow.value === service && service.isAvailable
        is A11yService -> A11yService.instance === service && service.isAvailable
        else -> false
    }

    fun hasOtherService(service: A11yCommonImpl): Boolean = otherService(service)?.let(::isLive) == true

    internal fun onA11yConnected(service: A11yCommonImpl): Boolean {
        // Construct the engine before promotion so an initialization failure leaves the old service alone.
        val engine = service.ruleEngine
        val lease = handoff.accept(service, otherService(service)?.takeIf(::isLive)) {
            !CrashRecovery.isRecoveryBlocked && isLive(service) && prefers(service)
        } ?: return isEffective(service)
        engine.onA11yConnected()
        runMainPost(1000L) {
            if (handoff.current !== lease) return@runMainPost
            if (!isLive(service)) {
                service.shutdown(true)
            } else {
                handoff.retire(lease, { otherService(service) }) {
                    isLive(service) && prefers(service) && !CrashRecovery.isRecoveryBlocked
                }?.shutdown(true)
            }
        }
        return true
    }

    private fun prefers(service: A11yCommonImpl): Boolean =
        currentAppUseA11y == (service.mode == AutomatorModeOption.A11yMode)

    internal fun onA11yDisconnected(service: A11yCommonImpl, allowRollback: Boolean) {
        val restored = handoff.disconnect(service) {
            // A failed candidate does not invalidate the last working service, even if the
            // candidate is still preferred. A blocked app or crash recovery must not restore it.
            allowRollback && isLive(it) && !currentAppBlocked && !CrashRecovery.isRecoveryBlocked
        } ?: return
        restored.service.ruleEngine.onA11yConnected()
    }

    // Snapshot/RPC callers own their roots. Only a rule query populates its selector cache.
    fun getRoot(service: A11yCommonImpl? = this.service): AccessibilityNodeInfo? =
        service?.ruleEngine?.safeActiveWindow

    fun compatWindows(): List<AccessibilityWindowInfo> {
        return try {
            service?.windowInfos
        } catch (_: Throwable) {
            null
        } ?: emptyList()
    }

    fun onScreenForcedActive() {
        service?.ruleEngine?.onScreenForcedActive()
    }

    internal suspend fun performActionBack(): Boolean {
        val admission = currentActionAdmission()
        val privilege = privilegeContextFlow.value
        if (admission.submitBlocking { privilege?.keyevent(KeyEvent.KEYCODE_BACK) == true }) return true
        return admission.submit {
            admission.gestureService?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) == true
        }
    }

    suspend fun screenshot(): Bitmap? = service?.screenshot()

    suspend fun execAction(gkdAction: GkdAction): ActionResult {
        val selectorResult = Selector.compile(gkdAction.selector)
        val selector = (selectorResult as? SelectorCompileResult.Success)?.value
            ?: throw RpcError(UiStrings.selector_invalid)
        val typeResult = selector.validateType(selectorTypeModel)
        if (typeResult is SelectorTypeResult.Failure) {
            throw RpcError(UiStrings.selector_type_error(typeResult.error.message))
        }
        val service = service ?: throw RpcError(UiStrings.service_not_connected)
        val lease = generation(service) ?: throw RpcError(UiStrings.service_not_connected)
        val activity = activityRuleFlow.value
        val window = service.ruleEngine.windowGeneration
        fun checkCurrent() {
            if (generation(service) !== lease) throw RpcError(UiStrings.service_not_connected)
            if (activityRuleFlow.value !== activity || service.ruleEngine.windowGeneration !== window) {
                throw RpcError(UiStrings.screen_nodes_unavailable)
            }
        }
        val root = requireActionRoot {
            checkCurrent()
            service.ruleEngine.readActionWindowOutcome(activity, lease).also { checkCurrent() }
        }
        // Root-relative selectors must use the same window as the initial lookup.
        val targetNode = A11yContext(
            getRoot = { root },
            interruptable = false,
        ).querySelfOrSelector(
            root, selector, MatchOptions(fastQuery = gkdAction.fastQuery)
        ) ?: throw RpcError(UiStrings.selector_node_not_found)
        val admission = newActionAdmission(activity, service, lease) {
            service.ruleEngine.windowGeneration === window
        }
        return withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            checkCurrent()
            performRpcAction(admission) {
                ActionPerformer
                    .getAction(gkdAction.action ?: ActionPerformer.None.action)
                    .perform(targetNode, gkdAction)
            }
        }
    }

    internal fun newActionAdmission(
        activity: ActivityRule,
        service: A11yCommonImpl,
        lease: Any,
        isRuleEligible: () -> Boolean = { true },
        canSubmit: () -> Boolean,
    ): ActionAdmission = ActionAdmission(
        gestureService = service as? A11yService,
        page = activity,
        lease = lease,
        currentPage = { activityRuleFlow.value },
        currentLease = { generation(service) },
        canSubmit = { !CrashRecovery.isRecoveryBlocked && !currentAppBlocked && canSubmit() },
        isRuleEligible = isRuleEligible,
        // accept/disconnect/retire are synchronized on this exact handoff monitor.
        underLocks = { submit -> A11yState.withTopActivityLock { synchronized(handoff, submit) } },
    )
}
