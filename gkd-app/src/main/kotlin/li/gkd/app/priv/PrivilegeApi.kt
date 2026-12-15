package li.gkd.app.priv

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import li.gkd.app.text.UiStrings
import li.gkd.app.ui.share.safeUiErrorMessage
import li.gkd.app.app
import li.gkd.app.appScope
import li.gkd.app.permission.PermissionStates
import li.gkd.app.platform.lifecycle.MainActivityVisibility
import li.gkd.app.platform.lifecycle.RuntimeStateSynchronizer
import li.gkd.app.platform.lifecycle.runIsolatedStep
import li.gkd.app.priv.shizuku.GkdShizukuExternalStartProvider
import li.gkd.app.service.ExposeService
import li.gkd.app.service.StatusService
import li.gkd.app.service.currentAppBlocked
import li.gkd.app.service.currentAppUseA11y
import li.gkd.app.service.updateTopTaskAppId
import li.gkd.app.store.AppStore.storeFlow
import li.gkd.app.util.LogUtils
import li.gkd.app.util.launchLogged
import li.gkd.app.util.runMainPost
import li.gkd.app.util.ToastUtils.toast
import priv.kit.core.Privilege
import priv.kit.core.PrivilegeServerInfo
import priv.kit.core.userservice.PrivilegeUserServiceProcess
import priv.kit.core.userservice.PrivilegeUserServiceSpec
import priv.kit.ui.PrivilegeUi
import priv.kit.ui.PrivilegeUiStartMethod
import rikka.shizuku.Shizuku

val currentUserId by lazy { android.os.Process.myUserHandle().hashCode() }

val privilegeContextFlow: StateFlow<PrivilegeContext?>
    field = MutableStateFlow(null)

private val contextRecovery = PrivilegeContextRecovery<PrivilegeServerInfo>(SystemClock::elapsedRealtime)
internal val failedPrivilegeServer: StateFlow<PrivilegeServerInfo?> get() = contextRecovery.failedServer
private fun canRecoverContext() = !CrashRecovery.isRecoveryBlocked && PrivilegeUi.desiredEnabled.value

private val userServiceSpec = PrivilegeUserServiceSpec(
    serviceClassName = UserService::class.java.name,
    // priv-kit 0.20 起 embedded 改为 process 枚举；version 随 UserService 实现或
    // AIDL 契约变更递增（v2：新增 createInstallResultSender），避免复用旧契约的残留服务。
    version = 2,
    process = PrivilegeUserServiceProcess.EMBEDDED,
)

private suspend fun clearPrivilegeContext(context: PrivilegeContext) {
    if (!privilegeContextFlow.compareAndSet(context, null)) return
    runIsolatedStep({ uiAutomationFlow.value?.shutdown(true) }) {
        LogUtils.d("shutdown previous automation failed", it.javaClass.simpleName)
    }
    try {
        context.destroy()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        LogUtils.d("destroy PrivilegeContext failed", e)
    }
}

internal suspend fun updatePrivilegeContext(serverInfo: PrivilegeServerInfo?, recovering: Boolean = false) =
    withContext(Dispatchers.IO) {
        contextRecovery.dispatchUpdate(
            server = serverInfo,
            recovering = recovering,
            isCurrent = { Privilege.serverState.value == serverInfo },
            canRecover = ::canRecoverContext,
            hasContext = { privilegeContextFlow.value?.serverInfo == serverInfo },
        ) {
            try {
                applyPrivilegeContext(serverInfo, recovering)
            } catch (error: Throwable) {
                // A timeout in bind/create must not cancel the process-wide serverState collector.
                currentCoroutineContext().ensureActive()
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                if (Privilege.serverState.value != serverInfo || (recovering && !canRecoverContext())) return@dispatchUpdate
                LogUtils.d("update PrivilegeContext failed", error.javaClass.simpleName)
                toast(UiStrings.privilege_service_state_update_failed(safeUiErrorMessage(error)))
                runIsolatedStep({ PermissionStates.refreshAll() }) {
                    LogUtils.d("refresh privilege state failed", it.javaClass.simpleName)
                }
            }
        }
    }

private suspend fun applyPrivilegeContext(serverInfo: PrivilegeServerInfo?, recovering: Boolean) {
    // 自动恢复与 serverState 收集器可能同时进入：以 Privilege 的当前状态为准，
    // 丢弃过期的 null / 旧 serverInfo，避免把刚连上的 context 又清掉。
    if (Privilege.serverState.value != serverInfo) return
    if (serverInfo == null) contextRecovery.reset()
    val oldContext = privilegeContextFlow.value
    if (oldContext?.serverInfo == serverInfo) return

    if (serverInfo != null) {
        if (oldContext != null) {
            clearPrivilegeContext(oldContext)
            runIsolatedStep({ PermissionStates.privilegeGranted.refresh() }) {
                LogUtils.d("refresh previous privilege state failed", it.javaClass.simpleName)
            }
        }

        var firstAttempt = true
        val privilegeContext = contextRecovery.create(
            server = serverInfo,
            isCurrent = { Privilege.serverState.value == serverInfo && (!recovering || canRecoverContext()) },
            canRetry = ::canRecoverContext,
            bind = {
                if (firstAttempt && !app.justStarted) toast(UiStrings.privilege_service_connecting)
                firstAttempt = false
                PrivilegeContext.create(serverInfo, Privilege.bindUserService(userServiceSpec))
            },
            discard = { it.destroy() },
        ) ?: return
        privilegeContextFlow.value = privilegeContext
        contextRecovery.reset()
        // Determine the foreground app before scheduling the global sync. An optional task lookup
        // must not suppress permission feedback or force another bind of a ready context.
        runIsolatedStep({
            privilegeContext.topCpn()?.let { cpn ->
                updateTopTaskAppId(cpn.packageName)
            }
            if (
                storeFlow.value.useAutomation &&
                !currentAppBlocked &&
                !currentAppUseA11y
            ) {
                AutomationService.tryConnect(true)
            }
        }) { LogUtils.d("initialize foreground app failed", it.javaClass.simpleName) }
        runIsolatedStep({ PermissionStates.refreshAll() }) {
            LogUtils.d("refresh privilege state failed", it.javaClass.simpleName)
        }
        privilegeContext.reportGrantFeedback(connected = true)
        // 特权通道就绪 == 「拿到 root」的时刻，这里补一次全局同步：RuntimeStateSynchronizer 先
        // grantSelf()（用特权进程给自己 pm grant WRITE_SECURE_SETTINGS）、再 refreshAll()，
        // 然后 armA11yService() 按工作模式把无障碍写进 secure settings 并校验重试
        // （fixRestartAutomatorService 那道门看的是 enableAutomator，它只有在无障碍已经跑起来之后
        // 才为 true，冷启动必然是 false，所以必须由不看那个标志位的 arm 分支来开）。
        // 缺这根线时，开机只有 App.onCreate 那一次同步，而它早于 root 就绪；之后就要等用户
        // 打开界面才补开无障碍 —— ColorOS 开机会关掉无障碍、临时 root 与 LSPosed 又普遍要
        // 软重启后才可用，正是这个时序。用事件驱动而不是轮询：Privilege.serverState 是
        // StateFlow，进程晚起或 root 先到都能立刻拿到当前状态。
        RuntimeStateSynchronizer.requestSync(loc = "privilege connected")
        if (StatusService.needRestart) {
            privilegeContext.startForegroundService(
                ExposeService.exposeIntent(expose = -1),
            )
        }
    } else if (oldContext != null) {
        clearPrivilegeContext(oldContext)
        PermissionStates.refreshAll()
        toast(UiStrings.privilege_service_disconnected)
    }
}

internal fun PrivilegeContext.reportGrantFeedback(connected: Boolean = false) {
    // Recheck the owner and latest result when the cold-start delay expires. A sync may
    // have completed in the meantime, or the connection may have been replaced.
    runMainPost(if (connected && app.justStarted) 1200L else 0L) {
        if (privilegeContextFlow.value !== this || Privilege.serverState.value != serverInfo) return@runMainPost
        val failures = selfGrantFailures
        when (grantFeedback.next(connected, failures, MainActivityVisibility.isVisible)) {
            PrivilegeGrantNotice.Connected -> toast(UiStrings.privilege_service_connect_success)
            PrivilegeGrantNotice.Partial -> toast(grantFailuresMessage(failures))
            null -> Unit
        }
    }
}

fun initPrivilege() {
    appScope.launchLogged(Dispatchers.IO) {
        var wasConnected = false
        Privilege.serverState.collect { serverInfo ->
            val disconnected = wasConnected && serverInfo == null
            wasConnected = serverInfo != null
            LogUtils.d("Privilege.serverState", serverInfo)
            if (serverInfo != null) clearPrivilegeRecoveryCooldown()
            updatePrivilegeContext(serverInfo)
            if (disconnected) requestPrivilegeRecovery()
        }
    }
    // Shizuku 进程（重新）起来时 binder 会到达：若上次正是用 Shizuku 方式启动特权、
    // 且 Shizuku 当前可拉起，立即绕过冷却恢复（上游 89fc47a，依赖 priv-kit 0.20 的
    // PrivilegeUi.getLastStartMethod）。其他启动方式（ADB/Root）不触发，避免误恢复。
    Shizuku.addBinderReceivedListener {
        appScope.launchLogged(Dispatchers.IO) {
            val shizukuStartMethod =
                PrivilegeUiStartMethod.External(GkdShizukuExternalStartProvider.id)
            if (
                PrivilegeUi.getLastStartMethod() == shizukuStartMethod &&
                GkdShizukuExternalStartProvider.snapshot(app).canStart
            ) {
                recoverPrivilege(ignoreCooldown = true)
            }
        }
    }
}
