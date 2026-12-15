package li.gkd.app.priv

import android.app.Application
import li.gkd.app.UiStringResources
import li.gkd.app.permission.AndroidPermissions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

class PrivilegeGrantFeedbackTest {
    private val feedback = PrivilegeGrantFeedback()
    private val failures = listOf("permission: backend diagnostic")

    @Test
    fun connectionReportsPartialInsteadOfSuccessAndSyncDoesNotRepeatIt() {
        assertEquals(PrivilegeGrantNotice.Partial, feedback.next(true, failures, true))
        assertNull(feedback.next(false, failures, true))
        assertNull(feedback.next(false, failures, true))
    }

    @Test
    fun coldStartSyncIsQuietAndDoesNotConsumeForegroundFeedback() {
        assertNull(feedback.next(true, failures, false))
        assertNull(feedback.next(false, failures, false))
        assertEquals(PrivilegeGrantNotice.Partial, feedback.next(false, failures, true))
        assertNull(feedback.next(true, failures, true))
    }

    @Test
    fun successfulSyncRearmsWarningWithoutAnnouncingAnotherConnection() {
        assertEquals(PrivilegeGrantNotice.Connected, feedback.next(true, emptyList(), true))
        assertEquals(PrivilegeGrantNotice.Partial, feedback.next(false, failures, true))
        assertNull(feedback.next(false, emptyList(), true))
        assertEquals(PrivilegeGrantNotice.Partial, feedback.next(false, failures, true))
    }

    @Test
    fun suppressesEquivalentFailuresButReportsChangesVisibleToTheUser() {
        val first = listOf("POST_NOTIFICATION", "WRITE_SECURE_SETTINGS:Missing")
        val same = listOf("WRITE_SECURE_SETTINGS:Timeout", AndroidPermissions.POST_NOTIFICATIONS)
        assertEquals(PrivilegeGrantNotice.Partial, feedback.next(true, first, true))
        assertNull(feedback.next(false, same, true))
        val changed = same + "SYSTEM_ALERT_WINDOW"
        assertNull(feedback.next(false, changed, false))
        assertEquals(PrivilegeGrantNotice.Partial, feedback.next(false, changed, true))
        assertNull(feedback.next(false, changed.reversed(), true))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN")
class PrivilegeGrantLabelsTest {
    @Test
    fun resolvesLiveLabelsInStableOrderWithoutBackendDiagnostics() {
        UiStringResources.attach(RuntimeEnvironment.getApplication())
        val failures = listOf(
            "POST_NOTIFICATION", AndroidPermissions.POST_NOTIFICATIONS,
            "private file path/unknown", "WRITE_SECURE_SETTINGS:secret stderr",
            "ACCESS_RESTRICTED_SETTINGS", AndroidPermissions.GET_APP_OPS_STATS,
            "android.permission.SECRET:more diagnostics",
        )
        val chinese = "特权服务已连接，以下权限未能授予：写入安全设置权限，通知权限，访问受限设置，查看应用操作记录，其他权限"
        assertEquals(chinese, grantFailuresMessage(failures))
        RuntimeEnvironment.setQualifiers("en-rUS")
        assertEquals(
            "Privileged service connected. Could not grant: Write secure settings, Notifications, " +
                "Access restricted settings, View app operation history, Other permissions",
            grantFailuresMessage(failures.reversed()),
        )
        assertEquals(
            "Privileged service connected. Could not grant: Display over other apps, Accessibility, " +
                "Special-use foreground service, View installed apps, Read and write external storage, Local network access",
            grantFailuresMessage(listOf(
                AndroidPermissions.GET_INSTALLED_APPS, AndroidPermissions.ACCESS_LOCAL_NETWORK,
                AndroidPermissions.READ_EXTERNAL_STORAGE,
                AndroidPermissions.WRITE_EXTERNAL_STORAGE, "ACCESS_ACCESSIBILITY", "SYSTEM_ALERT_WINDOW",
                "FOREGROUND_SERVICE_SPECIAL_USE",
            )),
        )
        RuntimeEnvironment.setQualifiers("fr-rFR")
        assertEquals(chinese, grantFailuresMessage(failures))
    }
}
