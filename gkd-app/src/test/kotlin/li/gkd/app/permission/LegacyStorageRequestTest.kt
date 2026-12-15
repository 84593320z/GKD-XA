package li.gkd.app.permission

import android.Manifest
import android.app.Application
import com.hjq.permissions.permission.PermissionLists
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LegacyStorageRequestTest {
    @Test
    fun legacyCheckAndRequestUseTheSameReadWritePair() {
        val expected = listOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        val write = PermissionLists.getWriteExternalStoragePermission()
        assertEquals(expected, AndroidPermissions.legacyStorage)
        assertEquals(expected, permissionRequestGroup(write, scopedStorage = false).map { it.permissionName })
        assertEquals(listOf(write), permissionRequestGroup(write, scopedStorage = true))
        val notifications = PermissionLists.getPostNotificationsPermission()
        assertEquals(listOf(notifications), permissionRequestGroup(notifications, scopedStorage = false))
    }
}
