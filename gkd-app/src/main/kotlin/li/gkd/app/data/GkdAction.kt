package li.gkd.app.data

import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import li.gkd.app.a11y.A11yRuntime
import li.gkd.app.a11y.currentActionAdmission
import li.gkd.app.a11y.dispatchGestureAndAwait
import li.gkd.app.priv.privilegeContextFlow
import li.gkd.app.priv.toHidden
import li.gkd.app.service.TrackService
import li.gkd.app.util.ScreenUtils
import kotlin.time.Duration.Companion.milliseconds

@Serializable
data class GkdAction(
    val selector: String,
    val fastQuery: Boolean = false,
    val action: String? = null,
    override val position: RawSubscription.Position? = null,
    override val swipeArg: RawSubscription.SwipeArg? = null,
) : RawSubscription.LocationProps

@Serializable
data class ActionResult(
    val action: String,
    val result: Boolean,
    val shell: Boolean = false,
    val position: Pair<Float, Float>? = null,
)

internal fun isFinitePosition(position: Pair<Float, Float>): Boolean = position.first.isFinite() && position.second.isFinite()

internal fun resolvePositionOrFallback(
    isExplicit: Boolean,
    calculated: Pair<Float, Float>?,
    fallback: Pair<Float, Float>,
): Pair<Float, Float>? = (if (isExplicit) calculated else fallback)?.takeIf(::isFinitePosition)

/** A successful IPC must never also be replayed as an accessibility gesture. */
internal suspend fun performPositionAction(
    action: String,
    position: Pair<Float, Float>,
    privileged: () -> Boolean,
    gesture: suspend () -> Boolean,
): ActionResult {
    val admission = currentActionAdmission()
    if (admission.submitBlocking(privileged)) {
        return ActionResult(action, true, shell = true, position = position)
    }
    // A failed IPC can outlive the page. Check before preparing a fallback and again at dispatch.
    admission.checkCurrent()
    return ActionResult(action, gesture(), position = position)
}

private suspend fun dispatchStroke(path: Path, duration: Long): Boolean = dispatchGestureAndAwait(
    GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, duration)).build()
)

private suspend fun performTap(
    action: String,
    node: AccessibilityNodeInfo,
    position: RawSubscription.Position?,
    duration: Long,
): ActionResult {
    val rect = node.toHidden.boundsInScreen
    val point = resolvePositionOrFallback(
        isExplicit = position != null,
        calculated = position?.calc(rect),
        fallback = ((rect.right + rect.left) / 2f) to ((rect.bottom + rect.top) / 2f),
    ) ?: return ActionResult(action, false)
    val (x, y) = point
    if (!ScreenUtils.inScreen(x, y)) return ActionResult(action, false, position = point)
    TrackService.addXyPosition(x, y)
    val privilege = privilegeContextFlow.value
    return performPositionAction(action, point, { privilege?.tap(x, y, duration) == true }) {
        dispatchStroke(Path().apply { moveTo(x, y) }, duration)
    }
}

sealed class ActionPerformer(val action: String) {
    abstract suspend fun perform(
        node: AccessibilityNodeInfo,
        locationProps: RawSubscription.LocationProps,
    ): ActionResult

    data object ClickNode : ActionPerformer("clickNode") {
        override suspend fun perform(
            node: AccessibilityNodeInfo,
            locationProps: RawSubscription.LocationProps,
        ): ActionResult {
            TrackService.addA11yNodePosition(node)
            val result = currentActionAdmission().submit { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
            return ActionResult(action, result)
        }
    }

    data object ClickCenter : ActionPerformer("clickCenter") {
        override suspend fun perform(
            node: AccessibilityNodeInfo,
            locationProps: RawSubscription.LocationProps,
        ): ActionResult {
            // Some apps ignore an instantaneous shell tap. Use the same duration for both paths.
            return performTap(action, node, locationProps.position, ViewConfiguration.getTapTimeout().toLong())
        }
    }

    data object Click : ActionPerformer("click") {
        override suspend fun perform(
            node: AccessibilityNodeInfo,
            locationProps: RawSubscription.LocationProps,
        ): ActionResult {
            if (node.isClickable) {
                val result = ClickNode.perform(node, locationProps)
                if (result.result) return result
            }
            return ClickCenter.perform(node, locationProps)
        }
    }

    data object LongClickNode : ActionPerformer("longClickNode") {
        override suspend fun perform(
            node: AccessibilityNodeInfo,
            locationProps: RawSubscription.LocationProps,
        ): ActionResult {
            TrackService.addA11yNodePosition(node)
            val result = currentActionAdmission().submit { node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK) }
            if (result) delay(LongClickCenter.LONG_DURATION.milliseconds)
            return ActionResult(action, result)
        }
    }

    data object LongClickCenter : ActionPerformer("longClickCenter") {
        // Some devices report a 300 ms long-press timeout that results in an ordinary click.
        const val LONG_DURATION = 500L
        override suspend fun perform(
            node: AccessibilityNodeInfo,
            locationProps: RawSubscription.LocationProps,
        ): ActionResult = performTap(action, node, locationProps.position, LONG_DURATION)
    }

    data object LongClick : ActionPerformer("longClick") {
        override suspend fun perform(
            node: AccessibilityNodeInfo,
            locationProps: RawSubscription.LocationProps,
        ): ActionResult {
            if (node.isLongClickable) {
                val result = LongClickNode.perform(node, locationProps)
                if (result.result) return result
            }
            return LongClickCenter.perform(node, locationProps)
        }
    }

    data object Back : ActionPerformer("back") {
        override suspend fun perform(
            node: AccessibilityNodeInfo,
            locationProps: RawSubscription.LocationProps,
        ): ActionResult = ActionResult(action, A11yRuntime.performActionBack())
    }

    data object None : ActionPerformer("none") {
        override suspend fun perform(
            node: AccessibilityNodeInfo,
            locationProps: RawSubscription.LocationProps,
        ): ActionResult = ActionResult(action, true)
    }

    data object Swipe : ActionPerformer("swipe") {
        override suspend fun perform(
            node: AccessibilityNodeInfo,
            locationProps: RawSubscription.LocationProps,
        ): ActionResult {
            val swipeArg = locationProps.swipeArg?.takeIf { it.isValid } ?: return ActionResult(action, false)
            val rect = node.toHidden.boundsInScreen
            val start = swipeArg.start.calc(rect)?.takeIf(::isFinitePosition) ?: return ActionResult(action, false)
            val end = swipeArg.end?.let { it.calc(rect)?.takeIf(::isFinitePosition) ?: return ActionResult(action, false) }
                ?: start
            val (startX, startY) = start
            val (endX, endY) = end
            if (!(ScreenUtils.inScreen(startX, startY) && ScreenUtils.inScreen(endX, endY))) {
                return ActionResult(action, false, position = end)
            }
            TrackService.addSwipePosition(startX, startY, endX, endY, swipeArg.duration)
            val privilege = privilegeContextFlow.value
            return performPositionAction(action, end, {
                privilege?.swipe(startX, startY, endX, endY, swipeArg.duration) == true
            }) {
                val path = Path().apply {
                    moveTo(startX, startY)
                    lineTo(endX, endY)
                }
                dispatchStroke(path, swipeArg.duration)
            }
        }
    }

    companion object {
        private val allSubObjects by lazy {
            arrayOf(
                ClickNode,
                ClickCenter,
                Click,
                LongClickNode,
                LongClickCenter,
                LongClick,
                Back,
                None,
                Swipe,
            )
        }

        fun getAction(action: String?): ActionPerformer {
            return allSubObjects.find { it.action == action } ?: Click
        }
    }
}
