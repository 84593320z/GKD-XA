package li.gkd.app.priv

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import priv.kit.ui.PrivilegeAdbPairingService
import priv.kit.ui.adb.pairing.PrivilegeAdbPairingNotificationEvent as Event
import priv.kit.ui.adb.pairing.PrivilegeAdbPairingNotificationUnavailableReason as Reason
import java.util.concurrent.TimeUnit

/** Exercises only the Android notification service. No discovery, backend or pairing is started. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PrivilegePairingServiceTest {
    private val application = RuntimeEnvironment.getApplication()
    private val controller = Robolectric.buildService(PrivilegeAdbPairingService::class.java)
    private val service get() = controller.get()
    private val events = mutableListOf<Event>()
    private val observer = CoroutineScope(Dispatchers.Unconfined)

    @Before
    fun setUp() {
        shadowOf(application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        observer.launch { PrivilegeAdbPairingService.notificationEvents.collect { events += it } }
        controller.create()
    }

    @After
    fun tearDown() {
        controller.destroy()
        observer.cancel()
    }

    private fun requestStart(owner: String = "owner"): Intent {
        assertTrue(PrivilegeAdbPairingService.start(application, owner, "searching"))
        return checkNotNull(shadowOf(application).nextStartedService)
    }

    private fun stopAction(): Intent {
        val notification = checkNotNull(shadowOf(service).lastForegroundNotification)
        val action = notification.actions.single { it.remoteInputs.isNullOrEmpty() }
        return Intent(shadowOf(checkNotNull(action.actionIntent)).savedIntent)
    }

    private fun submitRemoteInput() {
        val notification = checkNotNull(shadowOf(service).lastForegroundNotification)
        val action = notification.actions.single { !it.remoteInputs.isNullOrEmpty() }
        val inputs = checkNotNull(action.remoteInputs)
        val reply = Intent(shadowOf(checkNotNull(action.actionIntent)).savedIntent)
        val results = Bundle().apply { putCharSequence(inputs.single().resultKey, "123456") }
        RemoteInput.addResultsToIntent(inputs, reply, results)
        service.onStartCommand(reply, 0, 2)
        assertEquals(listOf(Event.Submit("owner", "123456")), events)
    }

    private fun assertStopped() {
        val shadow = shadowOf(service)
        assertTrue(shadow.isStoppedBySelf)
        assertTrue(shadow.isForegroundStopped)
        assertFalse(shadow.isLastForegroundNotificationAttached)
        val manager = application.getSystemService(NotificationManager::class.java)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test
    fun notificationRevokedAfterPreflightStillPromotesAndRemovesForeground() {
        val request = requestStart()
        shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        service.onStartCommand(request, 0, 1)
        assertTrue(shadowOf(service).lastForegroundNotificationId > 0)
        assertStopped()
        val event = events.single() as Event.Unavailable
        assertEquals("owner", event.ownerId)
        assertEquals(Reason.NOTIFICATION_PERMISSION_REQUIRED, event.reason)
    }

    @Test
    fun foregroundFailureIsReportedAndDoesNotAttachAnOwner() {
        shadowOf(service).setThrowInStartForeground(SecurityException("denied"))
        service.onStartCommand(requestStart(), 0, 1)
        assertStopped()
        assertEquals(Reason.FOREGROUND_SERVICE_FAILED, (events.single() as Event.Unavailable).reason)
    }

    @Test
    fun rejectedReplacementDoesNotStopTheActiveOwner() {
        service.onStartCommand(requestStart(), 0, 1)
        val replacement = requestStart("other")
        shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        service.onStartCommand(replacement, 0, 2)
        assertEquals("other", (events.single() as Event.Unavailable).ownerId)
        assertFalse(shadowOf(service).isStoppedBySelf)
        assertTrue(shadowOf(service).isLastForegroundNotificationAttached)
        service.onTimeout(2, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        assertEquals(Event.Stop("owner"), events.last())
        assertStopped()
    }

    @Test
    fun rejectedReplacementPreservesOriginalDeadlineAndUsesLatestStartId() {
        val main = shadowOf(Looper.getMainLooper())
        service.onStartCommand(requestStart(), 0, 1)
        main.idleFor(6, TimeUnit.MINUTES)
        val replacement = requestStart("other")
        shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        service.onStartCommand(replacement, 0, 2)
        main.idleFor(239, TimeUnit.SECONDS)
        assertEquals("other", (events.single() as Event.Unavailable).ownerId)
        assertFalse(shadowOf(service).isStoppedBySelf)
        main.idleFor(1, TimeUnit.SECONDS)
        assertEquals(2, events.size)
        assertEquals(Event.Stop("owner"), events.last())
        assertEquals(2, shadowOf(service).stopSelfId)
        assertStopped()
    }

    @Test
    fun rejectionExpiresOwnerWhoseTimerFiredWhileReplacementWasQueued() {
        service.onStartCommand(requestStart(), 0, 1)
        val replacement = requestStart("other")
        shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MINUTES)
        assertTrue(events.isEmpty())
        assertFalse(shadowOf(service).isStoppedBySelf)
        shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        service.onStartCommand(replacement, 0, 2)
        assertEquals(2, events.size)
        assertEquals("other", events.filterIsInstance<Event.Unavailable>().single().ownerId)
        assertEquals(Event.Stop("owner"), events.filterIsInstance<Event.Stop>().single())
        assertStopped()
    }

    @Test
    fun originalStopActionRemainsValidAfterRejectedReplacement() {
        service.onStartCommand(requestStart(), 0, 1)
        val stop = stopAction()
        val replacement = requestStart("other")
        shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        service.onStartCommand(replacement, 0, 2)
        assertEquals("other", (events.single() as Event.Unavailable).ownerId)
        service.onStartCommand(stop, 0, 3)
        assertEquals(2, events.size)
        assertEquals(Event.Stop("owner"), events.last())
        assertEquals(3, shadowOf(service).stopSelfId)
        assertStopped()
    }

    @Test
    fun revokedSameOwnerRestartRemovesUnavailableNotification() {
        service.onStartCommand(requestStart(), 0, 1)
        val restart = requestStart()
        shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        service.onStartCommand(restart, 0, 2)
        assertEquals("owner", (events.single() as Event.Unavailable).ownerId)
        assertEquals(2, shadowOf(service).stopSelfId)
        assertStopped()
    }

    @Test
    fun systemTimeoutStopsTheControllerOnceAndClearsNotifications() {
        service.onStartCommand(requestStart(), 0, 1)
        assertTrue(shadowOf(service).isLastForegroundNotificationAttached)
        service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MINUTES)
        assertEquals(listOf(Event.Stop("owner")), events)
        assertStopped()
    }

    @Test
    fun sameOwnerRestartDoesNotExtendTheTenMinuteControllerDeadline() {
        val main = shadowOf(Looper.getMainLooper())
        service.onStartCommand(requestStart(), 0, 1)
        main.idleFor(6, TimeUnit.MINUTES)
        service.onStartCommand(requestStart(), 0, 2)
        main.idleFor(3, TimeUnit.MINUTES)
        assertTrue(events.isEmpty())
        main.idleFor(1, TimeUnit.MINUTES)
        assertEquals(listOf(Event.Stop("owner")), events)
        assertStopped()
    }

    @Test
    fun controllerStopCancelsDeadlineWithoutSendingAStopBack() {
        service.onStartCommand(requestStart(), 0, 1)
        PrivilegeAdbPairingService.stop(application, "owner")
        shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MINUTES)
        assertTrue(events.isEmpty())
        assertStopped()
    }

    @Test
    fun delayedControllerStopDoesNotEchoOrAcceptNotificationStopDuringGrace() {
        val main = shadowOf(Looper.getMainLooper())
        service.onStartCommand(requestStart(), 0, 1)
        submitRemoteInput()
        PrivilegeAdbPairingService.stop(application, "owner")
        service.onStartCommand(stopAction(), 0, 3)
        main.idleFor(499, TimeUnit.MILLISECONDS)
        assertFalse(shadowOf(service).isStoppedBySelf)
        main.idleFor(1, TimeUnit.MILLISECONDS)
        assertEquals(listOf(Event.Submit("owner", "123456")), events)
        assertEquals(3, shadowOf(service).stopSelfId)
        assertStopped()
    }

    @Test
    fun sameOwnerStartQueuedBeforeGraceExpiresSurvivesDelayedCleanupAndOldActions() {
        service.onStartCommand(requestStart(), 0, 1)
        submitRemoteInput()
        val oldStop = stopAction()
        PrivilegeAdbPairingService.stop(application, "owner")
        val restart = requestStart()
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        assertFalse(shadowOf(service).isStoppedBySelf)
        service.onStartCommand(restart, 0, 3)
        service.onStartCommand(oldStop, 0, 4)
        assertFalse(shadowOf(service).isStoppedBySelf)
        assertTrue(shadowOf(service).isLastForegroundNotificationAttached)
        assertTrue(shadowOf(service).lastForegroundNotification.actions.any { !it.remoteInputs.isNullOrEmpty() })
        assertEquals(listOf(Event.Submit("owner", "123456")), events)
        service.onStartCommand(stopAction(), 0, 5)
        assertEquals(listOf(Event.Submit("owner", "123456"), Event.Stop("owner")), events)
        assertEquals(5, shadowOf(service).stopSelfId)
        assertStopped()
    }

    @Test
    fun staleSameOwnerStartRejectedWithoutStoppingItsSuccessor() {
        val stale = requestStart()
        val current = requestStart()
        service.onStartCommand(current, 0, 1)
        service.onStartCommand(stale, 0, 2)
        val rejection = events.single() as Event.StartRejected
        assertEquals("owner", rejection.ownerId)
        assertEquals(stale.getLongExtra("pairing_command_generation", -1L), rejection.requestGeneration)
        assertTrue(rejection.requestGeneration > 0L)
        assertFalse(shadowOf(service).isStoppedBySelf)
        service.onStartCommand(stopAction(), 0, 3)
        assertEquals(listOf(rejection, Event.Stop("owner")), events)
        assertStopped()
    }
}
