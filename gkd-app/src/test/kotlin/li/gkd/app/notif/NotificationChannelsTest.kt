package li.gkd.app.notif

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import androidx.core.app.NotificationManagerCompat
import li.gkd.app.R
import li.gkd.app.UiStringResources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NotificationChannelsTest {
    private val manager: NotificationManagerCompat by lazy {
        NotificationManagerCompat.from(RuntimeEnvironment.getApplication())
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun existingChannelSpecsFollowLanguageChangesWithoutRecreatingIds() {
        UiStringResources.attach(RuntimeEnvironment.getApplication())
        val channel = AppNotificationChannel.AiRuleReview
        assertEquals("AI 生成规则的审核提醒", channel.description)
        assertEquals("触发提示", AppNotificationChannel.Action.displayName)
        RuntimeEnvironment.setQualifiers("en-rUS")
        assertEquals("Review reminders for AI-generated rules", channel.description)
        assertEquals("Trigger feedback", AppNotificationChannel.Action.displayName)
        assertEquals("3", channel.id)
    }

    @Test
    fun missingChannelIsCreated() {
        val channel = channel("missing", NotificationManager.IMPORTANCE_DEFAULT)
        assertFalse(manager.ensureChannelKeepingUserSettings(channel))
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, manager.getNotificationChannel(channel.id)?.importance)
    }

    @Test
    fun foregroundChannelIsAvailableBeforeRuntimeInitialization() {
        val id = AppNotificationChannel.Service.id
        manager.deleteNotificationChannel(id)

        val context = RuntimeEnvironment.getApplication()
        NotificationChannels.ensureForForegroundService(context, AppNotificationChannel.Service)

        val created = manager.getNotificationChannel(id)
        assertEquals(AppNotificationChannel.Service.importance, created?.importance)
        assertEquals(context.getString(R.string.app_name), created?.name?.toString())
    }

    @Test
    fun foregroundChannelEnsurePreservesUserSettings() {
        val id = AppNotificationChannel.Service.id
        manager.deleteNotificationChannel(id)
        manager.createNotificationChannel(channel(id, NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Changed by user"
            setShowBadge(false)
        })

        NotificationChannels.ensureForForegroundService(
            RuntimeEnvironment.getApplication(),
            AppNotificationChannel.Service,
        )

        val actual = manager.getNotificationChannel(id)!!
        assertEquals(NotificationManager.IMPORTANCE_HIGH, actual.importance)
        assertEquals("Changed by user", actual.description)
        assertFalse(actual.canShowBadge())
    }

    @Test
    fun lowImportanceIsReportedWithoutOverwritingUserSetting() {
        val id = "low"
        manager.createNotificationChannel(channel(id, NotificationManager.IMPORTANCE_LOW))
        assertTrue(manager.ensureChannelKeepingUserSettings(channel(id, NotificationManager.IMPORTANCE_HIGH)))
        assertEquals(NotificationManager.IMPORTANCE_LOW, manager.getNotificationChannel(id)?.importance)
    }

    @Test
    fun existingChannelSettingsArePreserved() {
        val id = "custom"
        val existing = channel(id, NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Changed by user"
            setShowBadge(false)
        }
        manager.createNotificationChannel(existing)
        assertFalse(manager.ensureChannelKeepingUserSettings(channel(id, NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "App default description"
            setShowBadge(true)
        }))
        val actual = manager.getNotificationChannel(id)!!
        assertEquals(NotificationManager.IMPORTANCE_HIGH, actual.importance)
        assertEquals("Changed by user", actual.description)
        assertFalse(actual.canShowBadge())
    }

    private fun channel(id: String, importance: Int) = NotificationChannel(id, id, importance)
}
