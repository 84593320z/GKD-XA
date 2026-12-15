package li.gkd.app.a11y

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import li.gkd.app.data.ActionResult
import li.gkd.app.data.ResolvedRule
import li.gkd.app.data.RuleStatus

/** A settings snapshot catches pause/resume even when an asynchronous observer conflates it. */
internal class MatchGeneration(private val settings: Any, private val service: Any) {
    fun sameAs(other: MatchGeneration?): Boolean =
        other != null && settings === other.settings && service === other.service

    fun canSubmit(settings: Any, enabled: Boolean, service: Any?): Boolean =
        enabled && this.settings === settings && this.service === service
}

internal sealed interface RuleActionOutcome {
    data object SkipRule : RuleActionOutcome
    data object AbortQuery : RuleActionOutcome
    data class Performed(val result: ActionResult) : RuleActionOutcome
}

internal enum class MatchedRuleDecision { Outdated, Delayed, Ready }

/** Caller holds the same page lock used by updateTopActivity and resetOnActivityChange. */
internal inline fun prepareMatchedRule(
    rule: ResolvedRule,
    isCurrent: () -> Boolean,
    now: () -> Long = ::ruleNow,
    schedule: () -> Unit,
): MatchedRuleDecision {
    if (!isCurrent()) return MatchedRuleDecision.Outdated
    if (!rule.checkDelayAt(now())) return MatchedRuleDecision.Ready
    schedule()
    return MatchedRuleDecision.Delayed
}

/** Capture the reset cycle before validation; only that cycle may consume this result. */
internal suspend fun performRuleAction(
    rule: ResolvedRule,
    isCurrent: () -> Boolean,
    now: () -> Long = ::ruleNow,
    canSubmit: () -> Boolean = { true },
    perform: suspend () -> ActionResult,
): RuleActionOutcome {
    val attempt = rule.beginAction()
    val status = rule.statusAt(now())
    // Even if this rule expired during traversal, a stale page must trigger its trailing query.
    if (!isCurrent()) return RuleActionOutcome.AbortQuery
    currentCoroutineContext().ensureActive()
    // Fast preflight only. Actual submissions and fallbacks revalidate via ActionAdmission.
    if (!canSubmit()) return RuleActionOutcome.AbortQuery
    if (status != RuleStatus.StatusOk) return RuleActionOutcome.SkipRule
    val result = try {
        perform()
    } catch (rejection: ActionRejected) {
        // Preserve the engine's trailing query for stale targets and rejected fallbacks.
        if (!rejection.canSkipRule) throw rejection
        currentCoroutineContext().ensureActive()
        return RuleActionOutcome.SkipRule
    }
    if (result.result) rule.commitAction(attempt, now())
    return RuleActionOutcome.Performed(result)
}
