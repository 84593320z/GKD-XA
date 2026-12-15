package li.gkd.app.notif

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationManagerCompat
import li.gkd.app.text.UiStrings
import li.gkd.app.META
import li.gkd.app.R
import li.gkd.app.app

enum class AppNotificationChannel(
    val id: String,
    private val label: () -> String = { META.appName },
    private val channelDescription: () -> String? = { null },
    val importance: Int = NotificationManager.IMPORTANCE_LOW,
) {
    Service(id = "0"),
    Snapshot(id = "1", label = { UiStrings.snapshot_notification_channel }),
    AiRuleReview(
        id = "3",
        label = { UiStrings.ai_rule_review_channel },
        channelDescription = { UiStrings.ai_rule_review_channel_description },
        importance = NotificationManager.IMPORTANCE_DEFAULT,
    ),

    /** 触发提示 / 实时通知（默认重要性，便于系统与厂商提升为岛/胶囊） */
    Action(
        id = "2",
        label = { UiStrings.action_toast },
        channelDescription = { UiStrings.action_tip_channel_description },
        importance = NotificationManager.IMPORTANCE_DEFAULT,
    );

    val displayName: String get() = label()
    val description: String? get() = channelDescription()
}

object NotificationChannels {
    /**
     * Create a missing foreground channel before startForeground, even before async startup
     * reaches initialize(). Existing channels are left untouched so user settings survive.
     */
    internal fun ensureForForegroundService(context: Context, channel: AppNotificationChannel) {
        val manager = NotificationManagerCompat.from(context)
        if (manager.getNotificationChannel(channel.id) != null) return
        val displayName = if (channel == AppNotificationChannel.Service) {
            context.getString(R.string.app_name)
        } else {
            channel.displayName
        }
        manager.createNotificationChannel(
            NotificationChannel(channel.id, displayName, channel.importance).apply {
                description = channel.description
            },
        )
    }

    fun initialize() {
        val manager = NotificationManagerCompat.from(app)
        val channelIds = AppNotificationChannel.entries.mapTo(mutableSetOf()) { it.id }

        manager.notificationChannels
            .filter { it.id !in channelIds }
            .forEach { manager.deleteNotificationChannel(it.id) }

        manager.createNotificationChannels(
            AppNotificationChannel.entries.map { spec ->
                NotificationChannel(
                    spec.id,
                    spec.displayName,
                    spec.importance,
                ).apply {
                    description = spec.description
                }
            }
        )
    }
}

/**
 * 渠道缺失时才创建；已存在就保留用户 / ROM 改过的设置。不要为了「恢复」重要性删掉重建：同一 id
 * 重建时系统会恢复旧设置，结果只是清掉该渠道正在显示的通知，并在系统设置里多出「已删除的类别」。
 * @return 已有渠道的重要性是否低于 IMPORTANCE_DEFAULT（此时通知不会弹出，也难以提升为实时通知）
 */
internal fun NotificationManagerCompat.ensureChannelKeepingUserSettings(channel: NotificationChannel): Boolean {
    val existing = getNotificationChannel(channel.id)
    if (existing == null) {
        createNotificationChannel(channel)
        return false
    }
    return existing.importance < NotificationManager.IMPORTANCE_DEFAULT
}
