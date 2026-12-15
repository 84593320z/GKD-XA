package li.gkd.app.util

import li.gkd.app.text.UiStrings
import li.gkd.app.util.ToastUtils.toast

import android.app.Service
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import li.gkd.app.META
import li.gkd.app.app
import li.gkd.app.appRuntimeReady
import li.gkd.app.priv.CrashRecovery
import li.gkd.app.permission.PermissionStates
import li.gkd.app.platform.lifecycle.MainActivityVisibility
import li.gkd.app.ui.share.logUiError
import li.gkd.app.ui.share.safeUiErrorMessage
import li.songe.codeorigin.CallSite
import kotlin.reflect.KClass

internal fun checkPermissionWithToastPolicy(
    toastOnFailure: Boolean,
    checkWithToast: () -> Boolean,
    checkQuietly: () -> Boolean,
): Boolean = if (toastOnFailure) checkWithToast() else checkQuietly()

object IntentUtils {
    fun openWeChatScaner() {
        val intent = app.packageManager.getLaunchIntentForPackage("com.tencent.mm")?.apply {
            putExtra("LauncherUI.From.Scaner.Shortcut", true)
        }
        if (intent == null) {
            toast(UiStrings.wechat_unavailable)
            return
        }
        app.tryStartActivity(intent)
    }

    fun openA11ySettings() {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
        app.tryStartActivity(intent)
    }

    fun openAppDetailsSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = "package:${app.packageName}".toUri()
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        app.tryStartActivity(intent)
    }

    fun openUri(uri: String) {
        val parsedUri = try {
            uri.toUri()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logUiError("openUri", e)
            toast(UiStrings.link_invalid)
            return
        }
        openUri(parsedUri)
    }

    fun openUri(uri: Uri) {
        val intent = Intent(Intent.ACTION_VIEW, uri)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        app.tryStartActivity(intent)
    }

    fun <T : Service> stopServiceByClass(clazz: KClass<T>) {
        val intent = Intent(app, clazz.java)
        app.stopService(intent)
    }

    /**
     * @param toastOnFailure 无人值守的后台调用方（如开机自启周期任务）传 false：系统拒绝后台启动
     * 前台服务时只记日志，不在后台强制弹 Toast。
     */
    fun <T : Service> startForegroundServiceByClass(
        clazz: KClass<T>,
        @CallSite loc: String = "",
        toastOnFailure: Boolean = true,
    ) {
        if (!appRuntimeReady.isCompleted || CrashRecovery.isRecoveryBlocked) return
        val notificationAllowed = checkPermissionWithToastPolicy(
            toastOnFailure = toastOnFailure,
            checkWithToast = { PermissionStates.notification.checkOrToast(loc = loc) },
            checkQuietly = { PermissionStates.notification.updateAndGet() },
        )
        if (!notificationAllowed) return
        val specialUseAllowed = checkPermissionWithToastPolicy(
            toastOnFailure = toastOnFailure,
            checkWithToast = { PermissionStates.foregroundServiceSpecialUse.checkOrToast(loc = loc) },
            checkQuietly = { PermissionStates.foregroundServiceSpecialUse.updateAndGet() },
        )
        if (!specialUseAllowed) return
        val intent = Intent(app, clazz.java)
        try {
            app.startForegroundService(intent)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logUiError("startForegroundService ${clazz.simpleName}", e, loc = loc)
            if (!toastOnFailure) return
            val prefix = if (MainActivityVisibility.isVisible) "" else "${META.appName}: "
            toast(UiStrings.service_launch_failed(prefix, safeUiErrorMessage(e)), forced = true, loc = loc)
        }
    }
}
