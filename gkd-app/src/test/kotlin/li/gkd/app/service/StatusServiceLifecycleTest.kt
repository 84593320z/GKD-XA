package li.gkd.app.service

import li.gkd.app.notif.ForegroundNotificationKey
import li.gkd.app.notif.NotificationCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StatusServiceLifecycleTest {
    @Test
    fun statusUpdateReusesTheBootstrapNotificationIdAndChannel() {
        val status = NotificationCatalog.status(title = "GKD", text = "Running")


        assertEquals(ForegroundNotificationKey.Status.id, status.id)
        assertEquals(ForegroundNotificationKey.Status.channel, status.channel)
    }
    @Test
    fun bootWakeRetentionDependsOnSettingsNotCurrentServiceRunningState() {
        assertTrue(
            shouldKeepStatusServiceBootWake(
                enabled = true,
                notificationPermissionGranted = true,
                foregroundServicePermissionGranted = true,
            )
        )
        assertFalse(shouldKeepWake(enabled = false))
        assertFalse(shouldKeepWake(notificationPermissionGranted = false))
        assertFalse(shouldKeepWake(foregroundServicePermissionGranted = false))
    }

    @Test
    fun accessibilityConnectionFlowDistinguishesCreatedConnectedAndDisconnected() {
        val lifecycle = A11yServiceConnectionStateFlow()
        lifecycle.onConnected() // An out-of-order callback cannot establish a connection.
        assertEquals(A11yServiceConnectionState.Disconnected, lifecycle.state.value)

        lifecycle.onCreated()
        assertEquals(A11yServiceConnectionState.Created, lifecycle.state.value)
        assertFalse(lifecycle.state.value == A11yServiceConnectionState.Connected)

        lifecycle.onConnected()
        assertEquals(A11yServiceConnectionState.Connected, lifecycle.state.value)

        lifecycle.onDisconnected()
        assertEquals(A11yServiceConnectionState.Disconnected, lifecycle.state.value)
    }

    private fun shouldKeepWake(
        enabled: Boolean = true,
        notificationPermissionGranted: Boolean = true,
        foregroundServicePermissionGranted: Boolean = true,
    ) = shouldKeepStatusServiceBootWake(
        enabled = enabled,
        notificationPermissionGranted = notificationPermissionGranted,
        foregroundServicePermissionGranted = foregroundServicePermissionGranted,
    )
}
