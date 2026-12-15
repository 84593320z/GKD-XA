package li.gkd.app.platform.lifecycle

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import li.gkd.app.a11y.updateSystemDefaultAppId
import li.gkd.app.app
import li.gkd.app.appScope
import li.gkd.app.service.StatusService
import li.gkd.app.service.reconcileStatusServiceBootWake
import li.gkd.app.appRuntimeReady
import li.gkd.app.priv.CrashRecovery
import li.gkd.app.permission.PermissionStates
import li.gkd.app.priv.privilegeContextFlow
import li.gkd.app.priv.reportGrantFeedback
import li.gkd.app.service.armA11yService
import li.gkd.app.service.fixRestartAutomatorService
import li.gkd.app.util.LogUtils
import li.songe.codeorigin.CallSite

object RuntimeStateSynchronizer {
    private val requests = Channel<String>(Channel.CONFLATED)

    init {
        appScope.launch(Dispatchers.IO) {
            for (initialLoc in requests) {
                appRuntimeReady.await()
                if (CrashRecovery.isRecoveryBlocked) continue
                delay(COALESCE_DELAY_MILLIS)
                var loc = initialLoc
                while (true) {
                    loc = requests.tryReceive().getOrNull() ?: break
                }
                // 逐步隔离：任何一步抛异常都不能连累后面的步骤 —— 之前 updateSystemDefaultAppId
                // 在没有可解析 HOME 的设备上抛 NPE，会把 grantSelf / refreshAll / 自动开无障碍一起带走。
                runStep(loc, "updateSystemDefaultAppId") { updateSystemDefaultAppId() }
                val grantContext = privilegeContextFlow.value
                runStep(loc, "grantSelf") { grantContext?.grantSelf() }
                // Shizuku/ADB 的服务端没有 GRANT_RUNTIME_PERMISSIONS，grantSelf 拿不到写安全设置权限，
                // 这里用特权服务补一次 pm grant；必须在 refreshAll 之前，权限状态才会立刻反映到 UI。
                runStep(loc, "ensureWriteSecureSettings") { privilegeContextFlow.value?.ensureWriteSecureSettings() }
                runStep(loc, "refreshAll") { PermissionStates.refreshAll() }
                runStep(loc, "grantFeedback") { grantContext?.reportGrantFeedback() }
                // A persisted job can cold-start the process and race this independent sync.
                runStep(loc, "autoStartStatusService") { StatusService.autoStart(toastOnFailure = false) }
                runStep(loc, "reconcileStatusServiceBootWake") { reconcileStatusServiceBootWake(app) }
                runStep(loc, "fixRestartAutomatorService") { fixRestartAutomatorService() }
                runStep(loc, "armA11yService") { armA11yService(loc = "sync($loc)") }
            }
        }
    }

    fun requestSync(@CallSite loc: String = "") {
        check(requests.trySend(loc).isSuccess) { "运行时状态同步队列已关闭" }
    }

    private suspend fun runStep(
        loc: String,
        name: String,
        body: suspend () -> Unit,
    ) {
        if (CrashRecovery.isRecoveryBlocked) return
        runIsolatedStep(body) { e -> LogUtils.d(e, loc = "$loc -> $name") }
    }

    private const val COALESCE_DELAY_MILLIS = 50L
}

/**
 * 同步链单步隔离：只有本协程真的被取消时才向上传播；其余任何 Throwable 都只交给 [onFailure]
 * 记录，不能连累后续步骤 —— 包括 Error（如 ROM 缺隐藏 API 时的 NoSuchMethodError），
 * 以及步骤内部自己的 withTimeout 漏出来的 CancellationException（否则整个同步循环会永久退出）。
 */
internal suspend fun runIsolatedStep(
    body: suspend () -> Unit,
    onFailure: (Throwable) -> Unit,
) {
    try {
        body()
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        onFailure(e)
    } catch (e: Throwable) {
        onFailure(e)
    }
}
