package li.gkd.app.notif

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.net.toUri
import li.gkd.app.text.UiStrings
import li.gkd.app.MainActivity
import li.gkd.app.app
import li.gkd.app.permission.PermissionStates
import li.gkd.app.util.AndroidTarget
import li.gkd.app.util.LogUtils
import li.gkd.app.util.componentName

enum class NotificationPostResult {
    POSTED,
    PERMISSION_DENIED,
    NOTIFICATIONS_DISABLED,
    CHANNEL_MISSING,
    CHANNEL_DISABLED,
    FAILED,
}

internal fun notificationPostIfAvailable(
    permissionGranted: Boolean,
    notificationsEnabled: Boolean,
    channelImportance: Int?,
    dispatch: () -> Unit,
): NotificationPostResult {
    when {
        !permissionGranted -> return NotificationPostResult.PERMISSION_DENIED
        !notificationsEnabled -> return NotificationPostResult.NOTIFICATIONS_DISABLED
        channelImportance == null -> return NotificationPostResult.CHANNEL_MISSING
        channelImportance == NotificationManager.IMPORTANCE_NONE -> return NotificationPostResult.CHANNEL_DISABLED
    }
    return try {
        dispatch()
        NotificationPostResult.POSTED
    } catch (_: Exception) {
        NotificationPostResult.FAILED
    }
}

object NotificationDispatcher {
    private val pendingIntentFlags get() = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

    private fun build(spec: AppNotificationSpec): Notification {
        val contentIntent = PendingIntent.getActivity(
            app,
            spec.id,
            Intent().apply {
                component = MainActivity::class.componentName
                // MainActivity 使用 singleTask，由 onNewIntent 接收跳转；不能清空已有任务栈。
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
                data = spec.uri?.toUri()
            },
            pendingIntentFlags,
        )
        val builder = NotificationCompat.Builder(app, spec.channel.id)
            .setSmallIcon(spec.smallIcon)
            .setContentTitle(spec.title)
            .setContentText(spec.text)
            .setContentIntent(contentIntent)
            .setOngoing(spec.ongoing)
            .setAutoCancel(spec.autoCancel)

        spec.stopService?.let { serviceClass ->
            val stopIntent = PendingIntent.getBroadcast(
                app,
                spec.id,
                StopServiceReceiver.getIntent(serviceClass),
                pendingIntentFlags,
            )
            builder
                .setDeleteIntent(stopIntent)
                .addAction(0, UiStrings.action_stop, stopIntent)
        }
        return builder.build()
    }

    @SuppressLint("MissingPermission")
    fun postWithResult(notification: PostedNotification): NotificationPostResult {
        return try {
            val manager = NotificationManagerCompat.from(app)
            notificationPostIfAvailable(
                permissionGranted = PermissionStates.notification.updateAndGet(),
                notificationsEnabled = manager.areNotificationsEnabled(),
                channelImportance = manager.getNotificationChannel(notification.channel.id)?.importance,
            ) {
                manager.notify(notification.notificationTag, notification.id, build(notification))
            }
        } catch (_: Exception) {
            NotificationPostResult.FAILED
        }
    }

    fun post(notification: PostedNotification) {
        if (!PermissionStates.notification.updateAndGet()) return
        @SuppressLint("MissingPermission")
        NotificationManagerCompat.from(app).notify(notification.id, build(notification))
    }

    /**
     * 刷新已经 [startForeground] 过的前台通知：同 id 重发即可，系统仍把它当作该前台服务的通知
     * （保留 FLAG_FOREGROUND_SERVICE；Android 12+ 延迟展示期间也会记下最新内容），
     * 不必再调用 startForeground。
     */
    fun update(notification: ForegroundNotification) {
        if (!PermissionStates.notification.updateAndGet()) return
        @SuppressLint("MissingPermission")
        NotificationManagerCompat.from(app).notify(notification.id, build(notification))
    }

    private fun Service.refreshForegroundServicePermissionState() {
        if (!AndroidTarget.UPSIDE_DOWN_CAKE) return
        val serviceInfo = packageManager.getServiceInfo(
            ComponentName(this, javaClass),
            PackageManager.ComponentInfoFlags.of(0),
        )
        val usesSpecialUse =
            serviceInfo.foregroundServiceType and
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE != 0
        if (usesSpecialUse) PermissionStates.foregroundServiceSpecialUse.updateAndGet()
    }

    fun startForeground(service: Service, notification: ForegroundNotification): Boolean =
        startForeground(service, notification, notification.id)

    internal fun startForeground(
        service: Service,
        notification: ForegroundNotification,
        notificationId: Int,
    ): Boolean = attemptForegroundStart(
        start = {
            runCatching {
                NotificationChannels.ensureForForegroundService(service, notification.channel)
            }.onFailure { channelError ->
                runCatching { LogUtils.d("前台服务通知渠道准备失败", service.javaClass.name, channelError) }
            }
            ServiceCompat.startForeground(
                service,
                notificationId,
                build(notification),
                if (AndroidTarget.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST else -1,
            )
        },
        onFailure = { e ->
            if (e is SecurityException) {
                runCatching { service.refreshForegroundServicePermissionState() }
                    .onFailure { refreshError ->
                        LogUtils.d("前台服务权限状态刷新失败", service.javaClass.name, refreshError)
                    }
            }
            LogUtils.d("前台服务启动失败", service.javaClass.name, e)
            runCatching { ServiceCompat.stopForeground(service, ServiceCompat.STOP_FOREGROUND_REMOVE) }
                .onFailure { cleanupError ->
                    LogUtils.d("前台服务通知清理失败", service.javaClass.name, cleanupError)
                }
            service.stopSelf()
        },
    )

    internal fun attemptForegroundStart(
        start: () -> Unit,
        onFailure: (RuntimeException) -> Unit,
    ): Boolean = try {
        start()
        true
    } catch (e: RuntimeException) {
        onFailure(e)
        false
    }
}
