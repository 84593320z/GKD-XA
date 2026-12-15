package li.gkd.app.service

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import li.gkd.app.appRuntimeReady
import li.gkd.app.appStartupFailure
import li.gkd.app.priv.CrashRecovery
import li.gkd.app.util.LogUtils

private const val JOB_ID = 0x474b44 // 'G''K''D'
private const val BOOT_WAKE_INTERVAL_MILLIS = 15 * 60 * 1_000L

internal fun shouldKeepStatusServiceBootWake(
    enabled: Boolean,
    notificationPermissionGranted: Boolean,
    foregroundServicePermissionGranted: Boolean,
): Boolean = enabled && notificationPermissionGranted && foregroundServicePermissionGranted

class StatusServiceJobService : JobService() {
    private val serviceScope = MainScope()
    private var wakeJob: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        params ?: return false
        if (!reconcileStatusServiceBootWake(applicationContext, installIfMissing = false)) return false
        if (StatusService.isRunning.value) return false
        wakeJob?.cancel()
        wakeJob = serviceScope.launch {
            // A failed migration ends this attempt. Only an explicit retry in the app can
            // open the runtime gate again; the persisted job must not form a retry loop.
            val ready = coroutineScope {
                val failed = async { appStartupFailure.filterNotNull().first() }
                try {
                    select {
                        appRuntimeReady.onAwait { true }
                        failed.onAwait { false }
                    }
                } finally {
                    failed.cancel()
                }
            }
            if (ready) {
                try {
                    // 周期任务在后台跑，不享受前台服务启动豁免，被拒是常态：只记日志，不弹 Toast。
                    StatusService.autoStart(toastOnFailure = false)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    LogUtils.d("开机自启常驻通知失败", error)
                }
            }
            jobFinished(params, false)
            reconcileStatusServiceBootWake(applicationContext, installIfMissing = false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        wakeJob?.cancel()
        wakeJob = null
        // A periodic job already has a next run; never request a rapid retry on interruption.
        return false
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }
}

/** Best-effort wakeup when the ROM misses BOOT_COMPLETED; not an FGS start exemption. */
internal fun reconcileStatusServiceBootWake(
    context: Context,
    installIfMissing: Boolean = true,
): Boolean = synchronized(StatusService.lifecycleLock) {
    val ready = appRuntimeReady.isCompleted
    val keep = !CrashRecovery.isRecoveryBlocked && appStartupFailure.value == null &&
        (!ready || StatusService.shouldKeepBootWake)
    // While startup is pending, keep an existing persisted job but do not install a new one.
    if (keep && (!ready || !installIfMissing)) return@synchronized true

    val scheduler = context.getSystemService(JobScheduler::class.java) ?: return@synchronized keep
    if (!keep) {
        scheduler.cancel(JOB_ID)
        return@synchronized false
    }
    // Migrate a legacy one-shot job, but do not reset an installed periodic cadence.
    if (scheduler.getPendingJob(JOB_ID)?.isPeriodic != true) {
        val jobInfo = JobInfo.Builder(
            JOB_ID,
            ComponentName(context, StatusServiceJobService::class.java),
        ).setPersisted(true)
            .setPeriodic(BOOT_WAKE_INTERVAL_MILLIS)
            .build()
        val result = scheduler.schedule(jobInfo)
        if (result != JobScheduler.RESULT_SUCCESS) {
            LogUtils.d("注册常驻通知自启兜底失败: $result")
        }
    }
    true
}
