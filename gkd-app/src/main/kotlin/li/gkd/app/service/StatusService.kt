package li.gkd.app.service

import android.os.SystemClock
import androidx.lifecycle.lifecycleScope
import li.gkd.app.appRuntimeReady
import li.gkd.app.priv.CrashRecovery
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import li.gkd.app.text.UiStrings
import li.gkd.app.META
import li.gkd.app.a11y.useA11yServiceEnabledFlow
import li.gkd.app.app
import li.gkd.app.notif.NotificationCatalog
import li.gkd.app.permission.PermissionStates
import li.gkd.app.platform.lifecycle.MainActivityVisibility
import li.gkd.app.priv.PrivilegeServiceStatus
import li.gkd.app.priv.privilegeServiceStatusFlow
import li.gkd.app.priv.uiAutomationFlow
import li.gkd.app.store.AppStore
import li.gkd.app.store.AppStore.actionCountFlow
import li.gkd.app.store.AppStore.storeFlow
import li.gkd.app.notif.replaceNotificationTemplate
import li.gkd.app.data.appinfo.AppInfoRepository
import li.gkd.app.data.subscription.SubscriptionState
import li.gkd.app.ui.share.statusText
import li.gkd.app.util.IntentUtils
import kotlin.time.Duration.Companion.milliseconds

class StatusService : LifecycleHookService() {

    private val a11yServiceEnabledFlow by lazy { useA11yServiceEnabledFlow(lifecycleScope) }
    private fun statusTriple(): Triple<String, String, String?> {
        val a11yConnectionState = A11yService.connectionStateFlow.value
        val abRunning = a11yConnectionState == A11yServiceConnectionState.Connected
        val automationRunning = uiAutomationFlow.value != null
        val store = storeFlow.value
        val ruleSummary = SubscriptionState.ruleSummaryFlow.value
        val count = actionCountFlow.value
        val privilegeServiceStatus = privilegeServiceStatusFlow.value
        val title = if (store.useCustomNotifText) {
            store.customNotifTitle.replaceNotificationTemplate(ruleSummary, count)
        } else {
            META.appName
        }
        return if (PermissionStates.appOpsRestrictedFlow.value) {
            Triple(title, UiStrings.permission_restricted_reauthorize, "gkd://page/3")
        } else if (privilegeServiceStatus == PrivilegeServiceStatus.DisconnectedDesired) {
            Triple(title, UiStrings.privilege_service_connection_lost, "gkd://page/4")
        } else if (!automationRunning && !abRunning) {
            if (currentAppUseA11y) {
                val text = if (a11yServiceEnabledFlow.value) {
                    UiStrings.a11y_fault
                } else if (PermissionStates.writeSecureSettings.updateAndGet()) {
                    if (store.enableAutomator && store.enableBlockA11yAppList && a11yPartDisabledFlow.value) {
                        val name =
                            AppInfoRepository.appInfoMapFlow.value[topAppIdFlow.value]?.name ?: topAppIdFlow.value
                        UiStrings.service_partially_disabled_detail(name)
                    } else {
                        UiStrings.a11y_stopped
                    }
                } else {
                    UiStrings.a11y_unauthorized
                }
                Triple(title, text, defaultStatusNotification.uri)
            } else {
                val text =
                    if (store.enableAutomator && store.enableBlockA11yAppList && a11yPartDisabledFlow.value) {
                        val name =
                            AppInfoRepository.appInfoMapFlow.value[topAppIdFlow.value]?.name ?: topAppIdFlow.value
                        UiStrings.service_partially_disabled_detail(name)
                    } else {
                        UiStrings.automation_stopped
                    }
                Triple(title, text, defaultStatusNotification.uri)
            }
        } else if (!store.enableMatch) {
            Triple(title, UiStrings.rule_matching_pause, "gkd://page?tab=1")
        } else if (store.useCustomNotifText) {
            Triple(
                title,
                store.customNotifText.replaceNotificationTemplate(ruleSummary, count),
                defaultStatusNotification.uri
            )
        } else {
            Triple(title, ruleSummary.statusText(count), defaultStatusNotification.uri)
        }
    }

    init {
        useServicePresence(
            stateFlow = isRunning,
            name = UiStrings.persistent_notification,
            startToastDelayMillis = if (app.justStarted) 1000 else 0,
        )
        onCreated {
            // LifecycleHookService already promoted the bootstrap notification with this ID.
            // Replace its content through notify; do not repeat foreground checks/startForeground.
            defaultStatusNotification.update()
            lifecycleScope.launch {
                combine(
                    A11yService.connectionStateFlow,
                    uiAutomationFlow,
                    storeFlow,
                    SubscriptionState.ruleSummaryFlow,
                    privilegeServiceStatusFlow,
                    a11yServiceEnabledFlow,
                    PermissionStates.writeSecureSettings.stateFlow,
                    PermissionStates.appOpsRestrictedFlow,
                    topAppIdFlow,
                    actionCountFlow.debounce(1000L.milliseconds),
                ) {
                    statusTriple()
                }.distinctUntilChanged().collect {
                    // 上面已经 startForeground 过：之后内容不变就不刷新；变了只按同 id 重发通知，
                    // 不再每次都走前台预检（API 34+ 还有 getServiceInfo IPC）和 startForeground。
                    NotificationCatalog.status(
                        title = it.first,
                        text = it.second,
                        uri = it.third,
                    ).update()
                }
            }
        }
    }

    companion object {
        val isRunning: StateFlow<Boolean>
            field = MutableStateFlow(false)

        // Serialize the preference, automatic start, and JobScheduler reconciliation.
        internal val lifecycleLock = Any()

        internal val shouldKeepBootWake
            get() = appRuntimeReady.isCompleted && !CrashRecovery.isRecoveryBlocked &&
                shouldKeepStatusServiceBootWake(
                    enabled = storeFlow.value.enableStatusService,
                    notificationPermissionGranted = PermissionStates.notification.updateAndGet(),
                    foregroundServicePermissionGranted = PermissionStates.foregroundServiceSpecialUse.updateAndGet(),
                )

        val needRestart get() = !isRunning.value && shouldKeepBootWake

        private fun start(toastOnFailure: Boolean = true) =
            IntentUtils.startForegroundServiceByClass(StatusService::class, toastOnFailure = toastOnFailure)
        private fun stop() = IntentUtils.stopServiceByClass(StatusService::class)

        internal fun setEnabled(enabled: Boolean) {
            synchronized(lifecycleLock) {
                AppStore.updateSettings { it.copy(enableStatusService = enabled) }
                try {
                    if (enabled) start() else stop()
                } finally {
                    reconcileStatusServiceBootWake(app)
                }
            }
        }

        private var lastAutoStart: Long? = null
        /** 自动拉起默认仅在界面可见时提示。周期任务和全局同步始终传 false。 */
        fun autoStart(toastOnFailure: Boolean = MainActivityVisibility.isVisible) {
            synchronized(lifecycleLock) {
                if (!needRestart) return
                val now = SystemClock.elapsedRealtime()
                if (lastAutoStart?.let { now - it < 1000 } == true) return
                // Android may reject a background FGS start even when these permissions are granted.
                start(toastOnFailure)
                lastAutoStart = now
            }
        }
    }
}

private val defaultStatusNotification by lazy { NotificationCatalog.status() }
