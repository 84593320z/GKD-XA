package li.gkd.app.priv

import android.app.ActivityManager
import android.app.ITaskStackListener
import android.content.ComponentName
import android.os.Parcel
import android.view.Display
import li.gkd.app.a11y.A11yBlockingCalls
import li.gkd.app.a11y.A11yState
import li.gkd.app.a11y.ActivityScene
import li.gkd.app.a11y.updateTopActivity
import li.gkd.app.util.AndroidTarget

object CompatTaskStackListener : ITaskStackListener.Stub() {

    // https://github.com/gkd-kit/gkd/issues/941#issuecomment-2784035441
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = try {
        super.onTransact(code, data, reply, flags)
    } catch (_: Throwable) {
        true
    }

    override fun onTaskStackChanged() {
        val cpn = A11yBlockingCalls.foreground.call(100) {
            privilegeContextFlow.value?.topCpn()
        } ?: return
        A11yState.withTopActivityLock {
            if (lastFront.first > 0 && lastFront.second == cpn &&
                System.currentTimeMillis() - lastFront.first > 200
            ) {
                lastFront = defaultFront
                return@withTopActivityLock
            }
            updateTopActivity(
                appId = cpn.packageName,
                activityId = cpn.className,
                scene = ActivityScene.TaskStack,
            )
        }
    }

    private val defaultFront = 0L to ComponentName("", "")
    private var lastFront = defaultFront

    private fun onTaskMovedToFrontCompat(cpn: ComponentName? = null) {
        val resolvedCpn = cpn ?: A11yBlockingCalls.foreground.call(100) {
            privilegeContextFlow.value?.topCpn()
        } ?: return
        A11yState.withTopActivityLock {
            lastFront = System.currentTimeMillis() to resolvedCpn
            updateTopActivity(
                appId = resolvedCpn.packageName,
                activityId = resolvedCpn.className,
                scene = ActivityScene.TaskStack,
            )
        }
    }

    override fun onTaskMovedToFront(taskId: Int) {
        val taskInfo = A11yBlockingCalls.foreground.call(100) {
            privilegeContextFlow.value?.topTask()
        } ?: return
        if (taskInfo.id != taskId) return
        onTaskMovedToFrontCompat(taskInfo.topActivity)
    }

    override fun onTaskMovedToFront(taskInfo: ActivityManager.RunningTaskInfo) {
        if (AndroidTarget.Q && taskInfo.toHidden.displayId != Display.DEFAULT_DISPLAY) {
            return
        }
        onTaskMovedToFrontCompat(taskInfo.topActivity)
    }
}
