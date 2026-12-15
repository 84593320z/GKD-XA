package li.gkd.app.notif

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import li.gkd.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ActionTipNotifTest {
    @Test
    fun lowerActionChannelIsPreservedWithExistingNotification() {
        val context = RuntimeEnvironment.getApplication()
        val manager = NotificationManagerCompat.from(context)
        val channelId = AppNotificationChannel.Action.id
        val existingNotificationId = ActionTipNotif.ID + 1
        manager.cancel(existingNotificationId)
        manager.deleteNotificationChannel(channelId)
        manager.createNotificationChannel(
            NotificationChannel(channelId, AppNotificationChannel.Action.displayName, NotificationManager.IMPORTANCE_LOW),
        )

        try {
            manager.notify(
                existingNotificationId,
                NotificationCompat.Builder(context, channelId)
                    .setSmallIcon(R.drawable.ic_status)
                    .setContentTitle("Existing action-tip notification")
                    .build(),
            )
            assertTrue(
                manager.ensureChannelKeepingUserSettings(
                    NotificationChannel(channelId, AppNotificationChannel.Action.displayName, AppNotificationChannel.Action.importance),
                ),
            )
            assertEquals(NotificationManager.IMPORTANCE_LOW, manager.getNotificationChannel(channelId)?.importance)
            assertTrue(
                context.getSystemService(NotificationManager::class.java)
                    .activeNotifications.any { it.id == existingNotificationId },
            )
        } finally {
            manager.cancel(existingNotificationId)
            manager.deleteNotificationChannel(channelId)
        }
    }

    @Test
    fun settingsIntentTargetsActionChannel() {
        val context = RuntimeEnvironment.getApplication()
        val intent = ActionTipNotif.actionChannelSettingsIntent(context)

        assertEquals(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS, intent.action)
        assertEquals(context.packageName, intent.getStringExtra(Settings.EXTRA_APP_PACKAGE))
        assertEquals(AppNotificationChannel.Action.id, intent.getStringExtra(Settings.EXTRA_CHANNEL_ID))
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }
}
