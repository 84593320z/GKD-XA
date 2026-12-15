package li.gkd.app.service

import li.gkd.app.notif.ForegroundNotification
import li.gkd.app.notif.ForegroundNotificationKey
import li.gkd.app.notif.NotificationDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundServiceStartupTest {
    @Test
    fun foregroundPromotionPrecedesRuntimeGates() {
        val events = mutableListOf<String>()

        val initialized = initializeLifecycleServiceAfterForegroundPromotion(
            isForegroundService = { events += "manifest-service"; true },
            startForeground = { events += "promote"; true },
            runtimeReady = { events += "runtime-ready"; true },
            recoveryBlocked = { events += "recovery-check"; false },
            removeForeground = { events += "remove-foreground" },
            stopSelf = { events += "stop-self" },
            initialize = { events += "initialize" },
        )

        assertTrue(initialized)
        assertEquals(
            listOf("manifest-service", "promote", "runtime-ready", "recovery-check", "initialize"),
            events,
        )
    }

    @Test
    fun failedPromotionSkipsRuntimeGates() {
        val events = mutableListOf<String>()

        val initialized = initializeLifecycleServiceAfterForegroundPromotion(
            isForegroundService = { events += "manifest-service"; true },
            startForeground = { events += "promote"; false },
            runtimeReady = { error("runtime gate must wait for promotion") },
            recoveryBlocked = { error("recovery gate must wait for promotion") },
            removeForeground = { events += "remove-foreground" },
            stopSelf = { events += "stop-self" },
            initialize = { events += "initialize" },
        )

        assertFalse(initialized)
        assertEquals(listOf("manifest-service", "promote"), events)
    }

    @Test
    fun blockedRuntimeGateRemovesPromotionBeforeStopping() {
        val events = mutableListOf<String>()

        val initialized = initializeLifecycleServiceAfterForegroundPromotion(
            isForegroundService = { events += "manifest-service"; true },
            startForeground = { events += "promote"; true },
            runtimeReady = { events += "runtime-ready"; false },
            recoveryBlocked = { error("recovery gate is short-circuited") },
            removeForeground = { events += "remove-foreground" },
            stopSelf = { events += "stop-self" },
            initialize = { events += "initialize" },
        )

        assertFalse(initialized)
        assertEquals(
            listOf("manifest-service", "promote", "runtime-ready", "remove-foreground", "stop-self"),
            events,
        )
    }

    @Test
    fun recoveryBlockedRemovesPromotionBeforeStopping() {
        val events = mutableListOf<String>()

        val initialized = initializeLifecycleServiceAfterForegroundPromotion(
            isForegroundService = { events += "manifest-service"; true },
            startForeground = { events += "promote"; true },
            runtimeReady = { events += "runtime-ready"; true },
            recoveryBlocked = { events += "recovery-check"; true },
            removeForeground = { events += "remove-foreground" },
            stopSelf = { events += "stop-self" },
            initialize = { error("blocked service must not initialize") },
        )

        assertFalse(initialized)
        assertEquals(
            listOf("manifest-service", "promote", "runtime-ready", "recovery-check", "remove-foreground", "stop-self"),
            events,
        )
    }

    @Test
    fun nonForegroundServiceSkipsPromotion() {
        val events = mutableListOf<String>()

        val initialized = initializeLifecycleServiceAfterForegroundPromotion(
            isForegroundService = { events += "manifest-service"; false },
            startForeground = { error("undeclared service must not be promoted") },
            runtimeReady = { events += "runtime-ready"; true },
            recoveryBlocked = { events += "recovery-check"; false },
            removeForeground = { events += "remove-foreground" },
            stopSelf = { events += "stop-self" },
            initialize = { events += "initialize" },
        )

        assertTrue(initialized)
        assertEquals(listOf("manifest-service", "runtime-ready", "recovery-check", "initialize"), events)
    }

    @Test
    fun mappedForegroundServicesPromoteBeforeCreatedCallbacks() {
        val services = listOf(
            ScreenshotService::class.java to ForegroundNotificationKey.Screenshot,
            StatusService::class.java to ForegroundNotificationKey.Status,
            HttpService::class.java to ForegroundNotificationKey.Http,
            ButtonService::class.java to ForegroundNotificationKey.Button,
            ActivityService::class.java to ForegroundNotificationKey.Activity,
            EventService::class.java to ForegroundNotificationKey.Event,
            TrackService::class.java to ForegroundNotificationKey.Track,
        )

        services.forEach { (serviceClass, expectedKey) ->
            val notificationKey = LifecycleHookService.lifecycleBootstrapNotificationKey(serviceClass)
            assertEquals(expectedKey, notificationKey)
            val bootstrap = ForegroundNotification(key = expectedKey, title = "Bootstrap")
            assertEquals(expectedKey.id, bootstrap.id)

            val events = mutableListOf<String>()
            val initialized = initializeLifecycleServiceAfterForegroundPromotion(
                isForegroundService = { events += "manifest-service"; notificationKey != null },
                startForeground = { events += "promote"; true },
                runtimeReady = { events += "runtime-ready"; true },
                recoveryBlocked = { events += "recovery-check"; false },
                removeForeground = { events += "remove-foreground" },
                stopSelf = { events += "stop-self" },
                initialize = { events += "dispatchCreated" },
            )

            assertTrue(initialized)
            assertEquals(
                listOf("manifest-service", "promote", "runtime-ready", "recovery-check", "dispatchCreated"),
                events,
            )
        }
    }

    @Test
    fun platformStartFailureIsHandledAfterAttempt() {
        val failure = IllegalArgumentException("invalid foreground service type")
        val events = mutableListOf<String>()
        var observedFailure: RuntimeException? = null

        val started = NotificationDispatcher.attemptForegroundStart(
            start = {
                events += "startForeground"
                throw failure
            },
            onFailure = {
                events += "handleFailure"
                observedFailure = it
            },
        )

        assertFalse(started)
        assertSame(failure, observedFailure)
        assertEquals(listOf("startForeground", "handleFailure"), events)
    }

    @Test
    fun specialUseAppOpDenialIsHandledAfterPromotionAttempt() {
        val failure = SecurityException("special-use app-op denied")
        val events = mutableListOf<String>()
        var observedFailure: RuntimeException? = null

        val started = NotificationDispatcher.attemptForegroundStart(
            start = {
                events += "ServiceCompat.startForeground"
                throw failure
            },
            onFailure = {
                events += "refresh-special-use-app-op"
                events += "remove-foreground"
                events += "stop-self"
                observedFailure = it
            },
        )

        assertFalse(started)
        assertSame(failure, observedFailure)
        assertEquals(
            listOf(
                "ServiceCompat.startForeground",
                "refresh-special-use-app-op",
                "remove-foreground",
                "stop-self",
            ),
            events,
        )
    }

    @Test
    fun successfulPlatformStartDoesNotRunFailureHandler() {
        val events = mutableListOf<String>()

        val started = NotificationDispatcher.attemptForegroundStart(
            start = { events += "startForeground" },
            onFailure = { events += "handleFailure" },
        )

        assertTrue(started)
        assertEquals(listOf("startForeground"), events)
    }
}