package li.gkd.app.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

import li.gkd.app.text.UiStrings
import li.gkd.app.app
import li.gkd.app.appScope
import li.gkd.app.appRuntimeReady
import li.gkd.app.appStartupFailure
import li.gkd.app.priv.CrashRecovery
import li.gkd.app.notif.AppNotificationChannel
import li.gkd.app.notif.NotificationCatalog
import li.gkd.app.notif.NotificationDispatcher
import li.gkd.app.platform.lifecycle.RuntimeStateSynchronizer
import li.gkd.app.util.LogUtils
import li.gkd.app.snapshot.SnapshotCapture
import li.gkd.app.snapshot.SnapshotCaptureMode
import li.gkd.app.util.AiRuleGenerator
import li.gkd.app.ui.share.launchUi
import li.gkd.app.util.componentName
import li.gkd.app.util.runMainPost
import li.gkd.app.util.FolderUtils
import li.gkd.app.util.ToastUtils.toast

class ExposeService : Service() {
    private val commandLifecycle = ExposeServiceCommandLifecycle(appScope)
    private var latestStartId = 0
    private var pendingStartCount = 0
    private var latestStartResult: ExposeCommandDispatchResult? = null
    private var foregroundPromoted = false
    private val commandQueue = ExposeCommandQueue()

    private fun ensureExposeNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        ensureExposeServiceNotificationChannel(
            channelExists = { manager.getNotificationChannel(AppNotificationChannel.Service.id) != null },
            createChannel = {
                manager.createNotificationChannel(
                    NotificationChannel(
                        AppNotificationChannel.Service.id,
                        AppNotificationChannel.Service.displayName,
                        AppNotificationChannel.Service.importance,
                    )
                )
            },
        )
    }

    private fun ensureForegroundPromoted(): Boolean {
        foregroundPromoted = promoteExposeServiceIfNeeded(
            foregroundPromoted = foregroundPromoted,
            ensureNotificationChannel = ::ensureExposeNotificationChannel,
        ) {
            NotificationDispatcher.startForeground(this, NotificationCatalog.expose())
        }
        return foregroundPromoted
    }

    override fun onBind(intent: Intent?): Binder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Cleanup may have demoted this still-live service; restore foreground before any command gates.
        ensureForegroundPromoted()
        val startForegroundPromoted = foregroundPromoted
        latestStartId = startId
        latestStartResult = null
        pendingStartCount++
        commandLifecycle.scope.launchUi {
            var result: ExposeCommandDispatchResult? = null
            try {
                result = dispatchIntent(intent, startForegroundPromoted)
            } finally {
                pendingStartCount--
                if (latestStartId == startId) latestStartResult = result
                if (shouldScheduleExposeServiceCleanup(pendingStartCount, commandLifecycle.isActive)) {
                    val cleanupStartId = latestStartId
                    runMainPost(exposeServiceCleanupDelayMillis(latestStartResult)) {

                        cleanupExposeService(
                            cleanupStartId = cleanupStartId,
                            canCleanup = {
                                shouldCleanupExposeService(
                                    pendingStartCount = pendingStartCount,
                                    latestStartId = latestStartId,
                                    cleanupStartId = cleanupStartId,
                                    serviceActive = commandLifecycle.isActive,
                                )
                            },
                            demote = {
                                stopForeground(STOP_FOREGROUND_REMOVE)
                                foregroundPromoted = false
                            },
                            stopSelf = { id -> stopSelfResult(id) },
                            rePromote = { ensureForegroundPromoted() },
                        )
                    }
                }
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    suspend fun handleIntent(intent: Intent?) {
        dispatchIntent(intent)
    }

    private suspend fun dispatchIntent(
        intent: Intent?,
        foregroundPromotedForStart: Boolean = foregroundPromoted,
    ): ExposeCommandDispatchResult {
        // Promotion is synchronous; token validation and runtime readiness stay inside FIFO admission.
        val result = dispatchQueuedExposeCommand(
            queue = commandQueue,
            requireForegroundPromoted = {
                foregroundPromotedForStart
            },
            isTokenValid = { ExternalCallTokens.accepts(intent?.getStringExtra(TOKEN_EXTRA)) },
            awaitRuntimeReady = { awaitExposeRuntimeReadyOrStartupFailure() },
            isServiceActive = {
                commandLifecycle.isActive && foregroundPromotedForStart && foregroundPromoted
            },
            isRecoveryBlocked = { CrashRecovery.isRecoveryBlocked },
            dispatch = {
                val expose = intent?.getIntExtra("expose", 0) ?: 0
                val data = intent?.getStringExtra("data")
                LogUtils.d("ExposeService::handleIntent", expose, data)
                when (expose) {
                    -1 -> StatusService.autoStart()
                    0 -> SnapshotCaptureMode.AUTOMATIC.run(
                        capture = { SnapshotCapture.capture().id },
                        aiEnabled = li.gkd.app.store.AppStore.storeFlow.value.aiEnable,
                        generate = { id, bypass -> AiRuleGenerator.generateRule(id, allowWhenAiDisabled = bypass) },
                    )
                    1 -> {
                        toast(UiStrings.execution_success, forced = true)
                        RuntimeStateSynchronizer.requestSync()
                    }

                    else -> {
                        toast(UiStrings.external_call_unknown(expose, data), forced = true)
                    }
                }
            },
        )
        when (result) {
            ExposeCommandDispatchResult.PROMOTION_FAILED ->
                LogUtils.d("ExposeService::handleIntent 未执行：前台服务启动失败")
            ExposeCommandDispatchResult.REJECTED ->
                LogUtils.d("ExposeService::handleIntent 拒绝：token 不匹配")
            ExposeCommandDispatchResult.STARTUP_FAILED ->
                LogUtils.d("ExposeService::handleIntent 未执行：应用启动失败")
            ExposeCommandDispatchResult.STARTUP_TIMEOUT ->
                LogUtils.d("ExposeService::handleIntent 未执行：等待应用启动超时")
            ExposeCommandDispatchResult.RECOVERY_BLOCKED ->
                LogUtils.d("ExposeService::handleIntent 未执行：恢复流程阻止")
            ExposeCommandDispatchResult.SERVICE_STOPPED ->
                LogUtils.d("ExposeService::handleIntent 未执行：服务已停止或不在前台")
            ExposeCommandDispatchResult.DISPATCHED -> Unit
        }
        return result
    }

    override fun onCreate() {
        super.onCreate()
        // Foreground-service startup has a strict deadline; promote before disk token reads or readiness waits.
        ensureForegroundPromoted()

    }

    override fun onDestroy() {
        commandLifecycle.destroy()
        super.onDestroy()
    }

    companion object {
        const val TOKEN_EXTRA = "token"

        fun initCommandFile() {
            ExternalCallTokens.initializeCommandFile { token ->
                val commandText = renderExposeCommandText(
                    ExposeService::class.componentName.flattenToShortString(),
                    token,
                )
                FolderUtils.shFolder.resolve("expose.sh").apply {
                    AtomicFileWriter().write(this, commandText.toByteArray(Charsets.UTF_8))
                    setReadable(false, false)
                    setWritable(false, false)
                    setReadable(true, true)
                    setWritable(true, true)
                }
            }
        }

        fun exposeIntent(expose: Int, data: String? = null): Intent {
            return Intent(app, ExposeService::class.java).apply {
                putExtra("expose", expose)
                putExtra(TOKEN_EXTRA, ExternalCallTokens.token)
                if (data != null) {
                    putExtra("data", data)
                }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }
}

internal class ExposeServiceCommandLifecycle(parentScope: CoroutineScope) {
    private val job = SupervisorJob(parentScope.coroutineContext[Job])
    val scope = CoroutineScope(parentScope.coroutineContext + job)
    val isActive: Boolean get() = job.isActive

    fun destroy() {
        job.cancel()
    }
}

internal fun shouldScheduleExposeServiceCleanup(
    pendingStartCount: Int,
    serviceActive: Boolean,
): Boolean = pendingStartCount == 0 && serviceActive

internal fun shouldCleanupExposeService(
    pendingStartCount: Int,
    latestStartId: Int,
    cleanupStartId: Int,
    serviceActive: Boolean,
): Boolean = serviceActive && pendingStartCount == 0 && latestStartId == cleanupStartId

internal enum class ExposeCommandDispatchResult { PROMOTION_FAILED, REJECTED, STARTUP_FAILED, STARTUP_TIMEOUT, RECOVERY_BLOCKED, SERVICE_STOPPED, DISPATCHED }

internal fun exposeServiceCleanupDelayMillis(
    result: ExposeCommandDispatchResult?,
): Long = when (result) {
    ExposeCommandDispatchResult.PROMOTION_FAILED,
    ExposeCommandDispatchResult.REJECTED,
    ExposeCommandDispatchResult.STARTUP_FAILED,
    ExposeCommandDispatchResult.STARTUP_TIMEOUT,
    ExposeCommandDispatchResult.SERVICE_STOPPED -> 0L
    else -> 1_000L
}

internal class ExposeCommandQueue {
    private val mutex = Mutex()

    suspend fun <T> run(block: suspend () -> T): T = mutex.withLock { block() }
}

/**
 * Every promoted command enters the FIFO queue before token validation or runtime readiness waiting.
 * Do not cancel or drop valid commands on saturation: callers have no acknowledgement or safe redelivery.
 */
// 20 × START_WAIT_TIME (3s) leaves room for slow migrations while bounding FGS and FIFO retention.
internal const val EXPOSE_RUNTIME_READY_TIMEOUT_MILLIS = 60_000L

internal enum class ExposeRuntimeWaitResult { READY, STARTUP_FAILED, TIMED_OUT }

internal suspend fun awaitExposeRuntimeReadyOrStartupFailure(
    timeoutMillis: Long = EXPOSE_RUNTIME_READY_TIMEOUT_MILLIS,
    awaitRuntimeReady: suspend () -> Unit = { appRuntimeReady.await() },
    awaitStartupFailure: suspend () -> Unit = { appStartupFailure.first { it != null }; Unit },
): ExposeRuntimeWaitResult = coroutineScope {
    val ready = async {
        awaitRuntimeReady()
        ExposeRuntimeWaitResult.READY
    }
    val failed = async {
        awaitStartupFailure()
        ExposeRuntimeWaitResult.STARTUP_FAILED
    }
    try {
        withTimeoutOrNull(timeoutMillis) {
            select {
                ready.onAwait { it }
                failed.onAwait { it }
            }
        } ?: ExposeRuntimeWaitResult.TIMED_OUT
    } finally {
        ready.cancel()
        failed.cancel()
    }
}

internal suspend fun dispatchQueuedExposeCommand(
    queue: ExposeCommandQueue,
    requireForegroundPromoted: () -> Boolean,
    isTokenValid: suspend () -> Boolean,
    awaitRuntimeReady: suspend () -> ExposeRuntimeWaitResult,
    isRecoveryBlocked: () -> Boolean = { false },
    isServiceActive: () -> Boolean = { true },
    dispatch: suspend () -> Unit,
): ExposeCommandDispatchResult {
    if (!requireForegroundPromoted()) return ExposeCommandDispatchResult.PROMOTION_FAILED

    // FIFO admission happens before token I/O, runtime waiting, and side effects.
    return queue.run {
        if (!isTokenValid()) return@run ExposeCommandDispatchResult.REJECTED
        if (isRecoveryBlocked()) return@run ExposeCommandDispatchResult.RECOVERY_BLOCKED
        when (awaitRuntimeReady()) {
            ExposeRuntimeWaitResult.READY -> Unit
            ExposeRuntimeWaitResult.STARTUP_FAILED ->
                return@run if (isRecoveryBlocked()) {
                    ExposeCommandDispatchResult.RECOVERY_BLOCKED
                } else {
                    ExposeCommandDispatchResult.STARTUP_FAILED
                }

            ExposeRuntimeWaitResult.TIMED_OUT ->
                return@run if (isRecoveryBlocked()) {
                    ExposeCommandDispatchResult.RECOVERY_BLOCKED
                } else {
                    ExposeCommandDispatchResult.STARTUP_TIMEOUT
                }
        }
        // A credential can be reset during a cold start. Recheck it inside the same
        // queue slot, then check the service state after the last suspension point.
        if (!isTokenValid()) return@run ExposeCommandDispatchResult.REJECTED
        if (isRecoveryBlocked()) return@run ExposeCommandDispatchResult.RECOVERY_BLOCKED
        if (!isServiceActive()) return@run ExposeCommandDispatchResult.SERVICE_STOPPED
        dispatch()
        ExposeCommandDispatchResult.DISPATCHED
    }
}

internal fun cleanupExposeService(
    cleanupStartId: Int,
    canCleanup: () -> Boolean,
    demote: () -> Unit,
    stopSelf: (Int) -> Boolean,
    rePromote: () -> Unit,
): Boolean {
    if (!canCleanup()) return false
    // Remove the foreground notification before asking Android to stop this start.
    demote()
    // A false result means Android has a newer accepted start; restore foreground synchronously
    // so its eventual onStartCommand can be admitted without cleanup dropping the work.
    if (stopSelf(cleanupStartId)) return true
    rePromote()
    return false
}

internal fun ensureExposeServiceNotificationChannel(
    channelExists: () -> Boolean,
    createChannel: () -> Unit,
) {
    if (!channelExists()) createChannel()
}

internal fun promoteExposeServiceIfNeeded(
    foregroundPromoted: Boolean,
    ensureNotificationChannel: () -> Unit = {},
    promote: () -> Boolean,
): Boolean {
    if (foregroundPromoted) return true
    ensureNotificationChannel()
    return promote()
}

/**
 * 外部调用的共享密钥。放 noBackupFilesDir 而不是 storeFolder —— storeFolder 会被「导出日志」
 * 和备份带出去，token 落到别人手里等于这道门白开。
 *
 * expose.sh 里内嵌同一个 token 是可接受的：那个文件在应用自己的 filesDir/sh 下，能读到它的
 * 已经是 shell/root 级别权限，不在这道门要防的范围内（防的是设备上其它应用）。
 */
internal class ExternalCallTokenCommandLock {
    private val lock = Any()

    fun initialize(token: () -> String, writeCommand: (String) -> Unit) = synchronized(lock) {
        writeCommand(token())
    }

    fun <T> withLock(block: () -> T): T = synchronized(lock, block)
}

object ExternalCallTokens {
    private val tokenFile by lazy { app.noBackupFilesDir.resolve("expose_token.txt") }

    private val initialToken: String by lazy {
        runCatching { tokenFile.readText().trim() }.getOrNull()?.takeIf { it.length >= 16 } ?: run {
            val bytes = ByteArray(12).also { SecureRandom().nextBytes(it) }
            // android.util.Base64 没有 getUrlEncoder()（那是 java.util.Base64，要 API 26），
            // 这里用 Android 自己的 flags，避免抬高 minSdk。
            val generated = Base64.encodeToString(
                bytes,
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
            )
            tokenFile.parentFile?.mkdirs()
            AtomicFileWriter().write(tokenFile, generated.toByteArray(Charsets.UTF_8))
            generated
        }
    }

    private val commandFileLock = ExternalCallTokenCommandLock()
    @Volatile private var replacementToken: String? = null
    val token: String get() = replacementToken ?: initialToken

    internal fun initializeCommandFile(writeCommand: (String) -> Unit) =
        commandFileLock.initialize(token = { token }, writeCommand = writeCommand)

    suspend fun loadToken(): String = withExternalCallTokenIo { withLock { token } }

    private fun <T> withLock(block: () -> T): T = commandFileLock.withLock(block)

    suspend fun reset(): String = withExternalCallTokenIo { withLock {
        val oldToken = token
        val oldTokenBytes = tokenFile.takeIf { it.exists() }?.readBytes()
        val commandFile = FolderUtils.shFolder.resolve("expose.sh")
        val oldCommandBytes = commandFile.takeIf { it.exists() }?.readBytes()
        val fresh = generateToken()
        try {
            tokenFile.parentFile?.mkdirs()
            AtomicFileWriter().write(tokenFile, fresh.toByteArray(Charsets.UTF_8))
            replacementToken = fresh
            ExposeService.initCommandFile()
            fresh
        } catch (error: Throwable) {
            val rollbackFailures = mutableListOf<Throwable>()
            runCatching {
                if (oldTokenBytes == null) AtomicFileWriter().delete(tokenFile)
                else AtomicFileWriter().write(tokenFile, oldTokenBytes)
            }.onFailure(rollbackFailures::add)

            runCatching {
                if (oldCommandBytes == null) AtomicFileWriter().delete(commandFile)
                else AtomicFileWriter().write(commandFile, oldCommandBytes)
            }.onFailure(rollbackFailures::add)
            replacementToken = if (rollbackFailures.isEmpty()) oldToken else ""
            rollbackFailures.forEach(error::addSuppressed)
            throw error
        }
    }

    }

    private fun generateToken(): String {
        val bytes = ByteArray(12).also { SecureRandom().nextBytes(it) }
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    suspend fun accepts(candidate: String?): Boolean {
        if (candidate == null) return false
        return withExternalCallTokenIo {
            withLock {
                val currentToken = token
                currentToken.isNotEmpty() && MessageDigest.isEqual(currentToken.toByteArray(), candidate.toByteArray())
            }
        }
    }
}

internal suspend fun <T> withExternalCallTokenIo(block: () -> T): T =
    withContext(Dispatchers.IO) { block() }

private const val template = $$"""set -eu
echo '> start expose.sh'
expose="${1:-}"
data="${2:-}"
set -- -n {service}
if [ -n "$expose" ]; then
  set -- "$@" --ei expose "$expose"
fi
if [ -n "$data" ]; then
  set -- "$@" --es data "$data"
fi
set -- "$@" --es token {token}
am start-foreground-service "$@"
echo '> expose.sh end'
"""

internal fun renderExposeCommandText(service: String, token: String): String =
    template.replace("{service}", service).replace("{token}", token)
