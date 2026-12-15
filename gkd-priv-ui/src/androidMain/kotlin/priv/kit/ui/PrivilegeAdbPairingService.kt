// GKD-XA modification: foreground startup, pairing ownership and timeout cleanup. See gkd-priv-ui/README.md.
package priv.kit.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RestrictTo
import androidx.annotation.StringRes
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import priv.kit.ui.adb.pairing.PrivilegeAdbPairingInputState
import priv.kit.ui.adb.pairing.PrivilegeAdbPairingIntentContract
import priv.kit.ui.adb.pairing.PrivilegeAdbPairingNotificationEvent
import priv.kit.ui.adb.pairing.PrivilegeAdbPairingNotificationFactory
import priv.kit.ui.adb.pairing.PrivilegeAdbPairingNotificationSpec
import priv.kit.ui.adb.pairing.PrivilegeAdbPairingNotificationUnavailableReason
import priv.kit.ui.adb.pairing.isPrivilegeUiPairingCode
import priv.kit.ui.adb.pairing.toPrivilegeUiFailureKind

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP_PREFIX)
public class PrivilegeAdbPairingService public constructor() : LifecycleService() {
    private var pairingInputState = PrivilegeAdbPairingInputState()
    private var notificationSession: PairingNotificationSession? = null
    private val notificationOwnerId: String? get() = notificationSession?.ownerId
    private var lastRemoteInputSubmissionElapsedRealtime: Long = NO_REMOTE_INPUT_SUBMISSION
    private var pendingStopOwnerId: String? = null
    private var notificationSpec = PrivilegeAdbPairingNotificationSpec.Default
    private var notificationStatusText: PrivilegeUiText? = null
    private var notificationAcceptsPairingCode: Boolean = true
    private lateinit var notificationFactory: PrivilegeAdbPairingNotificationFactory
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pairingTimeoutRunnable: Runnable? = null
    private var attachedCommandGeneration: Long = 0L
    private var latestDeliveredStartId: Int = 0
    private var pendingStopGeneration: Long? = null
    private val pendingStopRunnable = Runnable {
        val ownerId = pendingStopOwnerId
        val generation = pendingStopGeneration
        if (ownerId == null || generation == null) return@Runnable
        // A queued START can supersede this cleanup before delivery. Keep the stop marker
        // until delivery so a new attachment cannot inherit the completed submission.
        stopNotificationService(generation, ownerId)
    }

    override fun onCreate() {
        super.onCreate()
        applyNotificationSpec(notificationSpec)
        cancelInputNotification(notificationSpec)
        cancelStatusNotification(notificationSpec)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        latestDeliveredStartId = maxOf(latestDeliveredStartId, startId)
        if (intent?.action != PrivilegeAdbPairingIntentContract.ACTION_START &&
            notificationOwnerId == null
        ) {
            prepareForeground(notificationSpec, notificationFactory, R.string.priv_ui_pairing_stopped)
            stopIfStaleStartAndIdle()
            return START_NOT_STICKY
        }
        if (intent != null && intent.action != PrivilegeAdbPairingIntentContract.ACTION_START &&
            !canContinue(intent, requiresInput = intent.action != PrivilegeAdbPairingIntentContract.ACTION_STOP)
        ) return START_NOT_STICKY
        val notification = when (intent?.action) {
            PrivilegeAdbPairingIntentContract.ACTION_START -> synchronized(commandLock) {
                val ownerId = requireNotNull(
                    intent.getStringExtra(PrivilegeAdbPairingIntentContract.EXTRA_NOTIFICATION_OWNER_ID),
                )
                val requestGeneration = intent.getLongExtra(EXTRA_COMMAND_GENERATION, NO_COMMAND_GENERATION)
                // A request can be cancelled or superseded while its START is queued.
                if (requestGeneration == NO_COMMAND_GENERATION ||
                    !commandGeneration.isCurrent(requestGeneration) || ownerId != latestOwnerId
                ) {
                    notificationEventState.tryEmit(
                        PrivilegeAdbPairingNotificationEvent.StartRejected(ownerId, requestGeneration),
                    )
                    if (notificationOwnerId == null) {
                        prepareForeground(notificationSpec, notificationFactory, R.string.priv_ui_pairing_stopped)
                        if (latestOwnerId == null) stopIfStaleStartAndIdle()
                    }
                    return START_NOT_STICKY
                }
                val requestedNotificationSpec = PrivilegeAdbPairingNotificationSpec(
                    channelId = requireNotNull(
                        intent.getStringExtra(
                            PrivilegeAdbPairingIntentContract.EXTRA_NOTIFICATION_CHANNEL_ID,
                        ),
                    ),
                    notificationId = intent.getIntExtra(
                        PrivilegeAdbPairingIntentContract.EXTRA_NOTIFICATION_ID,
                        0,
                    ),
                )
                val requestedNotificationFactory = PrivilegeAdbPairingNotificationFactory(
                    context = this,
                    notificationSpec = requestedNotificationSpec,
                    ownerId = ownerId,
                )
                // POST_NOTIFICATIONS can be revoked after startForegroundService(). The first
                // command still owes Android a foreground notification before any early exit.
                val ready = prepareForeground(
                    requestedNotificationSpec,
                    requestedNotificationFactory,
                    R.string.priv_ui_pairing_search_text,
                )
                if (!ready || !notificationsAvailable(this, requestedNotificationSpec.channelId)) {
                    handleRequestedNotificationUnavailable(
                        ownerId = ownerId,
                        requestedNotificationSpec = requestedNotificationSpec,
                        startId = startId,
                        requestGeneration = requestGeneration,
                        reason = if (ready) {
                            PrivilegeAdbPairingNotificationUnavailableReason.NOTIFICATION_PERMISSION_REQUIRED
                        } else {
                            PrivilegeAdbPairingNotificationUnavailableReason.FOREGROUND_SERVICE_FAILED
                        },
                    )
                    null
                } else {
                    val attached = attachOwner(
                        ownerId = ownerId,
                        requestedNotificationSpec = requestedNotificationSpec,
                        requestedNotificationFactory = requestedNotificationFactory,
                        requestedStartedAt = intent.getLongExtra(EXTRA_SESSION_STARTED_AT, SystemClock.elapsedRealtime()),
                        requestGeneration = requestGeneration,
                    )
                    if (!attached) {
                        notificationEventState.tryEmit(
                            PrivilegeAdbPairingNotificationEvent.StartRejected(ownerId, requestGeneration),
                        )
                        return START_NOT_STICKY
                    }
                    showPairingNotifications()
                }
            }
            PrivilegeAdbPairingIntentContract.ACTION_REPLY -> {
                submitPairingCode(
                    code = RemoteInput.getResultsFromIntent(intent)
                        ?.getCharSequence(PrivilegeAdbPairingIntentContract.REMOTE_INPUT_PAIRING_CODE)
                        ?.toString()
                        ?.trim()
                        .orEmpty(),
                    submittedViaRemoteInput = true,
                )
                null
            }
            PrivilegeAdbPairingIntentContract.ACTION_INPUT_LEFT -> {
                updatePairingInput { it.moveLeft() }
                null
            }
            PrivilegeAdbPairingIntentContract.ACTION_INPUT_UP -> {
                updatePairingInput { it.incrementDigit() }
                null
            }
            PrivilegeAdbPairingIntentContract.ACTION_INPUT_DOWN -> {
                updatePairingInput { it.decrementDigit() }
                null
            }
            PrivilegeAdbPairingIntentContract.ACTION_INPUT_RIGHT -> {
                updatePairingInput { it.moveRight() }
                null
            }
            PrivilegeAdbPairingIntentContract.ACTION_INPUT_SUBMIT -> {
                submitPairingCode(
                    code = pairingInputState.code,
                    submittedViaRemoteInput = false,
                )
                null
            }
            PrivilegeAdbPairingIntentContract.ACTION_STOP -> {
                stopPairing()
                null
            }
            else -> null
        }
        notification?.let(::startForegroundSafely)
        return START_NOT_STICKY
    }

    // Handler delays use uptime (excluding deep sleep). Recheck elapsed time at each boundary,
    // not just when arming the timer. Only a current Stop may interrupt a submission.
    private fun canContinue(command: Intent? = null, requiresInput: Boolean = false): Boolean {
        val session = notificationSession ?: return false
        val currentGeneration = commandGeneration.current()
        val pendingStopIsCurrent = pendingStopGeneration == currentGeneration
        if (attachedCommandGeneration != currentGeneration && !pendingStopIsCurrent) return false
        val decision = session.check(
            nowElapsedRealtime = SystemClock.elapsedRealtime(),
            stopping = pendingStopIsCurrent && pendingStopOwnerId == session.ownerId,
            commandOwnerId = if (command == null) session.ownerId else {
                command.getStringExtra(PrivilegeAdbPairingIntentContract.EXTRA_NOTIFICATION_OWNER_ID)
            },
            commandUri = if (command == null) session.actionUri else command.dataString,
            requiresInput = requiresInput,
            acceptsInput = notificationAcceptsPairingCode,
        )
        if (decision == PairingCommandDecision.EXPIRE) stopPairing()
        return decision == PairingCommandDecision.ALLOW
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "Pairing foreground service timed out (type=$fgsType)")
        stopPairing(pendingStopGeneration ?: attachedCommandGeneration)
    }

    private fun prepareForeground(
        spec: PrivilegeAdbPairingNotificationSpec,
        factory: PrivilegeAdbPairingNotificationFactory,
        @StringRes textResId: Int,
    ): Boolean = try {
        factory.ensureNotificationChannel()
        // A rejected replacement must leave the current owner's notification intact.
        if (notificationOwnerId == null) {
            val text = privilegeUiText(textResId).asString(this, PrivilegeUi.localeOverride)
            startForeground(spec.notificationId, factory.workingNotification(text))
        }
        true
    } catch (failure: RuntimeException) {
        Log.e(TAG, "Unable to start pairing foreground service", failure)
        false
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshNotifications()
    }

    private fun refreshNotifications() {
        if (!canContinue()) return
        notificationFactory.ensureNotificationChannel()
        showPairingNotifications()?.let(::startForegroundSafely)
    }

    override fun onDestroy() {
        val detachedOwnerId = notificationOwnerId
        removePairingTimeout()
        notificationSession = null
        cancelPendingStop()
        cancelInputNotification(notificationSpec)
        cancelStatusNotification(notificationSpec)
        clearActiveService(detachedOwnerId)
        detachedOwnerId?.let { ownerId ->
            notificationEventState.tryEmit(PrivilegeAdbPairingNotificationEvent.Detached(ownerId))
        }
        super.onDestroy()
    }

    private fun attachOwner(
        ownerId: String,
        requestedNotificationSpec: PrivilegeAdbPairingNotificationSpec,
        requestedNotificationFactory: PrivilegeAdbPairingNotificationFactory,
        requestedStartedAt: Long,
        requestGeneration: Long,
    ): Boolean = synchronized(commandLock) {
        if (!commandGeneration.mayStop(requestGeneration, ownerId, latestOwnerId)) return@synchronized false
        val previousSession = notificationSession?.takeIf { it.ownerId == ownerId && pendingStopOwnerId == null }
        cancelPendingStop()
        if (previousSession == null) {
            lastRemoteInputSubmissionElapsedRealtime = NO_REMOTE_INPUT_SUBMISSION
            pairingInputState = PrivilegeAdbPairingInputState()
        }
        val previousOwnerId = notificationOwnerId
        val previousNotificationSpec = notificationSpec
        if (previousOwnerId != null && previousNotificationSpec != requestedNotificationSpec) {
            cancelInputNotification(previousNotificationSpec)
            stopForeground(STOP_FOREGROUND_REMOVE)
            cancelStatusNotification(previousNotificationSpec)
        }
        if (previousOwnerId != null && previousOwnerId != ownerId) {
            notificationEventState.tryEmit(PrivilegeAdbPairingNotificationEvent.Detached(previousOwnerId))
        }
        notificationSpec = requestedNotificationSpec
        notificationFactory = requestedNotificationFactory
        if (previousSession == null || notificationAcceptsPairingCode) {
            notificationStatusText = latestStatusText
            notificationAcceptsPairingCode = latestAcceptsPairingCode
        }
        val now = SystemClock.elapsedRealtime()
        val startedAt = minOf(previousSession?.startedAtElapsedRealtime ?: now, requestedStartedAt)
        notificationSession = PairingNotificationSession(
            ownerId = ownerId,
            actionUri = notificationFactory.actionUri.toString(),
            startedAtElapsedRealtime = startedAt,
        )
        latestOwnerId = ownerId
        activeService = this
        adoptCommandGeneration(requestGeneration)
        true
    }

    private fun showPairingNotifications(): Notification? {
        if (!canContinue() || (notificationAcceptsPairingCode && !showInputNotification())) return null
        val text = (notificationStatusText ?: privilegeUiText(R.string.priv_ui_pairing_search_text))
            .asString(this, PrivilegeUi.localeOverride)
        return if (notificationAcceptsPairingCode) {
            notificationFactory.statusNotification(text)
        } else {
            notificationFactory.workingNotification(text)
        }
    }

    private fun updatePairingInput(
        transform: (PrivilegeAdbPairingInputState) -> PrivilegeAdbPairingInputState,
    ) {
        if (!canContinue(requiresInput = true) || !ensureNotificationUiAvailable()) return
        pairingInputState = transform(pairingInputState)
        showInputNotification()
    }

    private fun submitPairingCode(
        code: String,
        submittedViaRemoteInput: Boolean,
    ) {
        val ownerId = notificationOwnerId ?: return
        if (!canContinue(requiresInput = true) || !ensureNotificationUiAvailable() ||
            !code.isPrivilegeUiPairingCode()
        ) return
        val workingText = privilegeUiText(R.string.priv_ui_pairing_working_text)
        if (!storeLatestStatus(ownerId, workingText, acceptsPairingCode = false)) return
        if (submittedViaRemoteInput) {
            lastRemoteInputSubmissionElapsedRealtime = SystemClock.elapsedRealtime()
        }
        renderStatus(
            text = workingText,
            acceptsPairingCode = false,
        )
        if (notificationOwnerId == ownerId && canContinue()) {
            notificationEventState.tryEmit(PrivilegeAdbPairingNotificationEvent.Submit(ownerId, code))
        }
    }

    private fun renderStatus(
        text: PrivilegeUiText,
        acceptsPairingCode: Boolean,
    ) {
        if (!canContinue() || !ensureNotificationUiAvailable()) return
        notificationStatusText = text
        if (notificationAcceptsPairingCode != acceptsPairingCode) {
            notificationAcceptsPairingCode = acceptsPairingCode
            if (acceptsPairingCode) {
                if (!showInputNotification()) return
            } else {
                cancelInputNotification(notificationSpec)
            }
        }
        val resolvedText = text.asString(this, PrivilegeUi.localeOverride)
        val notification = if (acceptsPairingCode) {
            notificationFactory.statusNotification(resolvedText)
        } else {
            notificationFactory.workingNotification(resolvedText)
        }
        startForegroundSafely(notification)
    }

    private fun showInputNotification(): Boolean {
        if (!canContinue(requiresInput = true) || !ensureNotificationUiAvailable()) return false
        return try {
            notifyInputSafely(notificationFactory.inputNotification(pairingInputState))
            true
        } catch (_: SecurityException) {
            handleNotificationUnavailable(
                PrivilegeAdbPairingNotificationUnavailableReason.NOTIFICATION_PERMISSION_REQUIRED,
            )
            false
        }
    }

    private fun ensureNotificationUiAvailable(): Boolean {
        if (notificationsAvailable(this, notificationSpec.channelId)) return true
        handleNotificationUnavailable(
            PrivilegeAdbPairingNotificationUnavailableReason.NOTIFICATION_PERMISSION_REQUIRED,
        )
        return false
    }

    private fun handleNotificationUnavailable(
        reason: PrivilegeAdbPairingNotificationUnavailableReason,
    ) {
        val failureKind = reason.toPrivilegeUiFailureKind()
        notificationOwnerId?.let { ownerId ->
            notificationEventState.tryEmit(
                PrivilegeAdbPairingNotificationEvent.Unavailable(
                    ownerId = ownerId,
                    message = privilegeUiText(failureKind.messageResId)
                        .asString(this, PrivilegeUi.localeOverride),
                    reason = reason,
                ),
            )
        }
        stopNotificationService()
    }

    private fun handleRequestedNotificationUnavailable(
        ownerId: String,
        requestedNotificationSpec: PrivilegeAdbPairingNotificationSpec,
        startId: Int,
        requestGeneration: Long,
        reason: PrivilegeAdbPairingNotificationUnavailableReason,
    ) {
        if (!commandGeneration.isCurrent(requestGeneration) || latestOwnerId != ownerId) {
            notificationEventState.tryEmit(
                PrivilegeAdbPairingNotificationEvent.StartRejected(ownerId, requestGeneration),
            )
            return
        }
        val activeOwnerId = notificationOwnerId
        if (activeOwnerId == null) {
            latestOwnerId = null
            latestStatusText = null
            latestAcceptsPairingCode = true
            stopForeground(STOP_FOREGROUND_REMOVE)
            cancelInputNotification(requestedNotificationSpec)
            cancelStatusNotification(requestedNotificationSpec)
            stopSelf(maxOf(latestDeliveredStartId, startId))
        } else if (activeOwnerId == ownerId && notificationSpec == requestedNotificationSpec) {
            stopNotificationService(requestGeneration, ownerId)
        } else {
            restoreAttachedOwner(requestGeneration)
        }
        notificationEventState.tryEmit(
            PrivilegeAdbPairingNotificationEvent.Unavailable(
                ownerId = ownerId,
                message = privilegeUiText(reason.toPrivilegeUiFailureKind().messageResId)
                    .asString(this, PrivilegeUi.localeOverride),
                reason = reason,
            ),
        )
    }

    private fun stopPairing(
        requestGeneration: Long = attachedCommandGeneration,
        expectedOwnerId: String? = notificationOwnerId,
    ) {
        synchronized(commandLock) {
            val ownerId = expectedOwnerId ?: return
            if (!commandGeneration.mayStop(requestGeneration, ownerId, notificationOwnerId)) return
            // A controller-initiated stop may still be waiting for SystemUI's RemoteInput grace.
            // Its pairing operation is already complete, so leave the result intact.
            ownerId.takeUnless { it == pendingStopOwnerId }?.let {
                notificationEventState.tryEmit(PrivilegeAdbPairingNotificationEvent.Stop(ownerId))
            }
            stopNotificationService(requestGeneration, ownerId)
        }
    }

    private fun stopNotificationService(
        requestGeneration: Long = attachedCommandGeneration,
        expectedOwnerId: String? = notificationOwnerId,
    ) {
        synchronized(commandLock) {
            val ownerId = notificationOwnerId
            val stopStartId = ownerId?.let {
                commandGeneration.startIdForStop(
                    generation = requestGeneration,
                    requestedOwnerId = it,
                    activeOwnerId = expectedOwnerId,
                    latestDeliveredStartId = latestDeliveredStartId,
                )
            }
            if ((ownerId != null && stopStartId == null) || (ownerId == null && latestOwnerId != null)) return
            notificationSession = null
            removePairingTimeout()
            cancelPendingStop()
            lastRemoteInputSubmissionElapsedRealtime = NO_REMOTE_INPUT_SUBMISSION
            if (latestOwnerId == ownerId) {
                latestOwnerId = null
                latestStatusText = null
                latestAcceptsPairingCode = true
            }
            notificationStatusText = null
            notificationAcceptsPairingCode = true
            cancelInputNotification(notificationSpec)
            clearActiveService(ownerId)
            stopForeground(STOP_FOREGROUND_REMOVE)
            cancelStatusNotification(notificationSpec)
            (stopStartId ?: latestDeliveredStartId.takeIf { it > 0 })?.let(::stopSelf)
        }
    }

    private fun requestStop(ownerId: String, requestGeneration: Long) {
        if (notificationOwnerId != ownerId) return
        val graceMillis = remainingRemoteInputDismissGraceMillis()
        if (graceMillis <= 0L) {
            stopNotificationService(requestGeneration, ownerId)
            return
        }
        cancelInputNotification(notificationSpec)
        pendingStopOwnerId = ownerId
        pendingStopGeneration = requestGeneration
        mainHandler.removeCallbacks(pendingStopRunnable)
        mainHandler.postDelayed(pendingStopRunnable, graceMillis)
    }

    // Rejection and cancellation both invalidate the queued START. Its predecessor's timer
    // may already have fired while superseded, so recalculate from the original start time.
    private fun restoreAttachedOwner(requestGeneration: Long) {
        val ownerId = notificationOwnerId ?: return
        latestOwnerId = ownerId
        latestStatusText = notificationStatusText
        latestAcceptsPairingCode = notificationAcceptsPairingCode
        if (pendingStopOwnerId == ownerId) {
            requestStop(ownerId, requestGeneration)
        } else {
            adoptCommandGeneration(requestGeneration)
        }
    }

    private fun adoptCommandGeneration(requestGeneration: Long) {
        attachedCommandGeneration = requestGeneration
        removePairingTimeout()
        notificationSession?.let { session ->
            val remaining = remainingPairingSessionMillis(
                session.startedAtElapsedRealtime,
                SystemClock.elapsedRealtime(),
            )
            if (remaining == 0L) stopPairing(requestGeneration, session.ownerId) else {
                val timeout = Runnable { stopPairing(requestGeneration, session.ownerId) }
                pairingTimeoutRunnable = timeout
                mainHandler.postDelayed(timeout, remaining)
            }
        }
    }

    private fun remainingRemoteInputDismissGraceMillis(): Long {
        val submittedAt = lastRemoteInputSubmissionElapsedRealtime
        if (submittedAt == NO_REMOTE_INPUT_SUBMISSION) return 0L
        val elapsed = SystemClock.elapsedRealtime() - submittedAt
        return (REMOTE_INPUT_DISMISS_GRACE_MILLIS - elapsed).coerceAtLeast(0L)
    }

    private fun cancelPendingStop() {
        pendingStopOwnerId = null
        pendingStopGeneration = null
        mainHandler.removeCallbacks(pendingStopRunnable)
    }

    private fun removePairingTimeout() {
        pairingTimeoutRunnable?.let(mainHandler::removeCallbacks)
        pairingTimeoutRunnable = null
    }

    private fun stopIfStaleStartAndIdle() {
        synchronized(commandLock) {
            if (notificationOwnerId != null || latestOwnerId != null) return
            stopForeground(STOP_FOREGROUND_REMOVE)
            if (latestDeliveredStartId > 0) stopSelf(latestDeliveredStartId)
        }
    }

    private fun cancelInputNotification(spec: PrivilegeAdbPairingNotificationSpec) {
        notificationManager.cancel(spec.inputNotificationId)
    }

    private fun cancelStatusNotification(spec: PrivilegeAdbPairingNotificationSpec) {
        notificationManager.cancel(spec.notificationId)
    }

    private fun applyNotificationSpec(spec: PrivilegeAdbPairingNotificationSpec) {
        notificationSpec = spec
        notificationFactory = PrivilegeAdbPairingNotificationFactory(
            context = this,
            notificationSpec = spec,
        )
    }

    private fun startForegroundSafely(notification: Notification) {
        if (!canContinue() || !ensureNotificationUiAvailable()) return
        try {
            startForeground(notificationSpec.notificationId, notification)
        } catch (throwable: Throwable) {
            Log.e(TAG, "Unable to start pairing foreground service", throwable)
            handleNotificationUnavailable(
                PrivilegeAdbPairingNotificationUnavailableReason.FOREGROUND_SERVICE_FAILED,
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun notifyInputSafely(notification: Notification) {
        notificationManager.notify(notificationSpec.inputNotificationId, notification)
    }

    private fun clearActiveService(ownerId: String?) {
        if (activeService === this) {
            activeService = null
        }
        if (latestOwnerId == ownerId) {
            latestOwnerId = null
            latestStatusText = null
            latestAcceptsPairingCode = true
        }
    }

    private val notificationManager: NotificationManagerCompat
        get() = NotificationManagerCompat.from(this)

    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP_PREFIX)
    public companion object {
        internal fun refreshLocale() {
            activeService?.refreshNotifications()
        }

        @Volatile
        private var activeService: PrivilegeAdbPairingService? = null

        @Volatile
        private var latestOwnerId: String? = null

        @Volatile
        private var latestStatusText: PrivilegeUiText? = null

        @Volatile
        private var latestAcceptsPairingCode: Boolean = true

        private val commandLock = Any()
        private val commandGeneration = PairingCommandGeneration()

        private val notificationEventState = MutableSharedFlow<PrivilegeAdbPairingNotificationEvent>(
            extraBufferCapacity = 16,
        )

        @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP_PREFIX)
        public val notificationEvents: SharedFlow<PrivilegeAdbPairingNotificationEvent> =
            notificationEventState.asSharedFlow()

        public fun start(
            context: Context,
            ownerId: String,
            statusText: String,
        ): Boolean = startWithText(
            context = context,
            ownerId = ownerId,
            statusText = PrivilegeUiText.Literal(statusText),
            notificationChannelId = PrivilegeAdbPairingIntentContract.NOTIFICATION_CHANNEL_ID,
            notificationId = PrivilegeAdbPairingIntentContract.NOTIFICATION_ID,
        ) != null

        internal fun startWithText(
            context: Context,
            ownerId: String,
            statusText: PrivilegeUiText,
            notificationChannelId: String,
            notificationId: Int,
            sessionStartedAtElapsedRealtime: Long = SystemClock.elapsedRealtime(),
        ): Long? {
            require(ownerId.isNotBlank()) { "ownerId must not be blank" }
            if (!notificationsAvailable(context, notificationChannelId)) {
                activeService
                    ?.takeIf { service ->
                        service.notificationOwnerId == ownerId &&
                            service.notificationSpec.channelId == notificationChannelId &&
                            service.notificationSpec.notificationId == notificationId
                    }
                    ?.handleNotificationUnavailable(
                        PrivilegeAdbPairingNotificationUnavailableReason.NOTIFICATION_PERMISSION_REQUIRED,
                    )
                return null
            }
            synchronized(commandLock) {
                val previousOwnerId = latestOwnerId
                val previousStatusText = latestStatusText
                val previousAcceptsPairingCode = latestAcceptsPairingCode
                val previousGeneration = commandGeneration.current()
                val requestGeneration = commandGeneration.accept()
                latestOwnerId = ownerId
                latestStatusText = statusText
                latestAcceptsPairingCode = true
                try {
                    context.startForegroundService(
                        Intent(context, PrivilegeAdbPairingService::class.java)
                            .setAction(PrivilegeAdbPairingIntentContract.ACTION_START)
                            .putExtra(EXTRA_COMMAND_GENERATION, requestGeneration)
                            .putExtra(EXTRA_SESSION_STARTED_AT, sessionStartedAtElapsedRealtime)
                            .putExtra(PrivilegeAdbPairingIntentContract.EXTRA_NOTIFICATION_OWNER_ID, ownerId)
                            .putExtra(
                                PrivilegeAdbPairingIntentContract.EXTRA_NOTIFICATION_CHANNEL_ID,
                                notificationChannelId,
                            )
                            .putExtra(
                                PrivilegeAdbPairingIntentContract.EXTRA_NOTIFICATION_ID,
                                notificationId,
                            ),
                    )
                } catch (throwable: Throwable) {
                    latestOwnerId = previousOwnerId
                    latestStatusText = previousStatusText
                    latestAcceptsPairingCode = previousAcceptsPairingCode
                    commandGeneration.restoreIfCurrent(requestGeneration, previousGeneration)
                    throw throwable
                }
                return requestGeneration
            }
        }

        public fun stop(context: Context, ownerId: String) {
            synchronized(commandLock) {
                if (latestOwnerId != ownerId) return
                val requestGeneration = commandGeneration.accept()
                activeService?.let { service ->
                    if (service.notificationOwnerId == ownerId) {
                        service.requestStop(ownerId, requestGeneration)
                    } else {
                        service.restoreAttachedOwner(requestGeneration)
                    }
                    return
                }
                latestOwnerId = null
                latestStatusText = null
                latestAcceptsPairingCode = true
                context.stopService(Intent(context, PrivilegeAdbPairingService::class.java))
            }
        }

        internal fun updateStatus(
            ownerId: String,
            text: PrivilegeUiText,
            acceptsPairingCode: Boolean = true,
        ) {
            if (!storeLatestStatus(ownerId, text, acceptsPairingCode)) return
            activeService
                ?.takeIf { it.notificationOwnerId == ownerId }
                ?.renderStatus(text, acceptsPairingCode)
        }

        private fun storeLatestStatus(
            ownerId: String,
            text: PrivilegeUiText,
            acceptsPairingCode: Boolean,
        ): Boolean {
            if (latestOwnerId != ownerId) return false
            latestStatusText = text
            latestAcceptsPairingCode = acceptsPairingCode
            return true
        }

        internal fun isRunning(ownerId: String): Boolean =
            activeService?.notificationOwnerId == ownerId

        internal fun isRequested(ownerId: String): Boolean =
            latestOwnerId == ownerId

        private fun notificationsAvailable(
            context: Context,
            notificationChannelId: String,
        ): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return false
            }
            val manager = NotificationManagerCompat.from(context)
            if (!manager.areNotificationsEnabled()) return false
            return manager.getNotificationChannel(notificationChannelId)
                ?.importance != NotificationManager.IMPORTANCE_NONE
        }

        private const val TAG = "PrivKitPairing"
        private const val EXTRA_COMMAND_GENERATION = "pairing_command_generation"
        private const val EXTRA_SESSION_STARTED_AT = "session_started_at_elapsed_realtime"
        private const val NO_REMOTE_INPUT_SUBMISSION: Long = -1L
        private const val NO_COMMAND_GENERATION: Long = -1L

        // SystemUI releases a sent RemoteInput's lifetime extension on a 200 ms timer. Keep the
        // acknowledgement alive beyond that window, with headroom for OEM SystemUI scheduling.
        private const val REMOTE_INPUT_DISMISS_GRACE_MILLIS: Long = 500L
    }
}
