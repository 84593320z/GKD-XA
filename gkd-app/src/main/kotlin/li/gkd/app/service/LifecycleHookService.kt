package li.gkd.app.service

import android.content.Intent
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import li.gkd.app.appRuntimeReady
import li.gkd.app.notif.ForegroundNotificationKey
import li.gkd.app.notif.NotificationCatalog
import li.gkd.app.notif.NotificationDispatcher
import li.gkd.app.priv.CrashRecovery
import li.gkd.app.platform.lifecycle.LifecycleHooks
import li.gkd.app.util.LogUtils
import li.songe.codeorigin.CallSite

internal fun initializeLifecycleServiceAfterForegroundPromotion(
    isForegroundService: () -> Boolean,
    startForeground: () -> Boolean,
    runtimeReady: () -> Boolean,
    recoveryBlocked: () -> Boolean,
    removeForeground: () -> Unit,
    stopSelf: () -> Unit,
    initialize: () -> Unit,
): Boolean {
    val foregroundPromoted = if (isForegroundService()) {
        if (!startForeground()) return false
        true
    } else {
        false
    }
    if (!runtimeReady() || recoveryBlocked()) {
        if (foregroundPromoted) runCatching(removeForeground)
        stopSelf()
        return false
    }
    initialize()
    return true
}

abstract class LifecycleHookService : LifecycleService() {
    private val lifecycleHooks = LifecycleHooks()
    protected var runtimeInitialized = false
        private set

    fun onCreated(callback: () -> Unit) = lifecycleHooks.onCreated(callback)

    fun onDestroyed(
        @CallSite loc: String = "",
        callback: () -> Unit,
    ) = lifecycleHooks.onDestroyed(loc = loc, callback = callback)

    fun useLogLifecycle(@CallSite loc: String = "") {
        lifecycleHooks.useLogLifecycle(owner = this, loc = loc)
    }

    companion object {
        internal fun lifecycleBootstrapNotificationKey(serviceClass: Class<*>): ForegroundNotificationKey? =
            when (serviceClass) {
                ScreenshotService::class.java -> ForegroundNotificationKey.Screenshot
                StatusService::class.java -> ForegroundNotificationKey.Status
                HttpService::class.java -> ForegroundNotificationKey.Http
                ButtonService::class.java -> ForegroundNotificationKey.Button
                ActivityService::class.java -> ForegroundNotificationKey.Activity
                EventService::class.java -> ForegroundNotificationKey.Event
                TrackService::class.java -> ForegroundNotificationKey.Track
                else -> null
            }
    }

    private fun foregroundBootstrapNotificationKey(): ForegroundNotificationKey? =
        lifecycleBootstrapNotificationKey(javaClass)

    final override fun onCreate() {
        super.onCreate()
        val notificationKey = foregroundBootstrapNotificationKey()
        initializeLifecycleServiceAfterForegroundPromotion(
            isForegroundService = { notificationKey != null },
            startForeground = {
                NotificationDispatcher.startForeground(
                    this,
                    NotificationCatalog.bootstrap(checkNotNull(notificationKey)),
                )
            },
            runtimeReady = { appRuntimeReady.isCompleted },
            recoveryBlocked = { CrashRecovery.isRecoveryBlocked },
            removeForeground = {
                runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
                    .onFailure { cleanupError ->
                        LogUtils.d("前台服务通知清理失败", javaClass.name, cleanupError)
                    }
            },
            stopSelf = { stopSelf() },
            initialize = {
                runtimeInitialized = true
                lifecycleHooks.dispatchCreated()
            },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val result = super.onStartCommand(intent, flags, startId)
        if (!runtimeInitialized || CrashRecovery.isRecoveryBlocked) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        return result
    }

    final override fun onDestroy() {
        if (runtimeInitialized) {
            lifecycleHooks.dispatchDestroyed()
            runtimeInitialized = false
        }
        super.onDestroy()
    }
}
