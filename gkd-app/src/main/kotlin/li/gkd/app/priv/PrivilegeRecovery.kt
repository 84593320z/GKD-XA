package li.gkd.app.priv

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import li.gkd.app.appScope
import li.gkd.app.util.LogUtils
import li.gkd.app.util.launchLogged
import priv.kit.core.Privilege
import priv.kit.ui.PrivilegeUi
import java.util.concurrent.atomic.AtomicReference

private const val RECOVERY_COOLDOWN_MILLIS = 10 * 60 * 1000L
private val recoveryMutex = Mutex()
private var recoveryAllowedAt = 0L

// Separate from server startup: rebinding a live server never launches a root/Shizuku prompt.
// dispatchUpdate serializes the foreground and initial collector race, including publication.
internal class PrivilegeContextRecovery<S : Any>(
    private val now: () -> Long,
    private val beforeRetry: suspend () -> Unit = { delay(500L) },
) {
    val failedServer = MutableStateFlow<S?>(null)
    private var retryAt = 0L
    private val updateMutex = Mutex()
    private val pendingRetry = AtomicReference<Any?>(null)

    // Decide while holding the bind lock, before this event can create its own failure.
    // Only a later recovery event arriving during an existing cooldown gets a delayed turn.
    suspend fun dispatchUpdate(
        server: S?,
        recovering: Boolean,
        isCurrent: () -> Boolean,
        canRecover: () -> Boolean,
        hasContext: () -> Boolean,
        wait: suspend (Long) -> Unit = { delay(it) },
        update: suspend () -> Unit,
    ) {
        fun eligible() = isCurrent() && (!recovering || (canRecover() && !hasContext()))
        val ticket = Any()
        val waitMillis = updateMutex.withLock {
            if (!eligible()) return
            val remaining = if (server != null && failedServer.value == server) retryAt - now() else 0L
            if (remaining <= 0L) {
                // An immediate turn (including a replacement server) supersedes an old timer.
                pendingRetry.set(null)
                update()
                return
            }
            if (!recovering || !pendingRetry.compareAndSet(null, ticket)) return
            remaining
        }
        try {
            wait(waitMillis)
            updateMutex.withLock {
                if (!pendingRetry.compareAndSet(ticket, null) || !eligible()) return
                update()
            }
        } finally {
            // Cancellation must release our slot without waiting for another server to bind.
            pendingRetry.compareAndSet(ticket, null)
        }
    }

    fun reset() {
        pendingRetry.set(null)
        failedServer.value = null
        retryAt = 0L
    }

    suspend fun <C : Any> create(
        server: S,
        isCurrent: () -> Boolean,
        canRetry: () -> Boolean,
        bind: suspend () -> C,
        discard: suspend (C) -> Unit,
    ): C? {
        if (failedServer.value == server && now() < retryAt) return null
        if (failedServer.value != server) reset()
        repeat(2) { attempt ->
            if (!isCurrent()) return null
            val candidate = try {
                bind()
            } catch (error: Throwable) {
                currentCoroutineContext().ensureActive()
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                if (!isCurrent()) return null
                if (attempt == 0) {
                    beforeRetry()
                    if (!isCurrent()) return null
                    if (canRetry()) return@repeat
                }
                // No timer after exhaustion. Only a later recovery event can reopen this window.
                retryAt = now() + 5_000L
                failedServer.value = server
                throw error
            }
            if (currentCoroutineContext().isActive && isCurrent()) return candidate
            withContext(NonCancellable) { discard(candidate) }
            currentCoroutineContext().ensureActive()
            return null
        }
        return null
    }
}

/**
 * 特权服务断开后（Shizuku 重启 / 服务被杀 / 用户切回前台）自动重连。
 * 只在用户仍想要特权（[PrivilegeUi.desiredEnabled]）且不在冷却期时尝试；
 * 连续失败进 10 分钟冷却，避免把 Shizuku 的拉起弹窗刷屏。
 * 例外：Shizuku binder 刚到达且上次正是用 Shizuku 方式启动的（上游 89fc47a 的
 * 精确触发），说明 Shizuku 刚活过来、用户意图明确，此时 ignoreCooldown 绕过冷却。
 * 上游同时把通用冷却砍到 3 秒，XA 不跟：保留 10 分钟防刷屏，只取精确触发这一半。
 */
fun requestPrivilegeRecovery() {
    appScope.launchLogged(Dispatchers.IO) { recoverPrivilege() }
}

suspend fun recoverPrivilege(ignoreCooldown: Boolean = false) {
    val server = recoveryMutex.withLock {
        li.gkd.app.appRuntimeReady.await()
        if (CrashRecovery.isRecoveryBlocked || !PrivilegeUi.desiredEnabled.value) return
        Privilege.serverState.value?.let { return@withLock it }
        val now = SystemClock.elapsedRealtime()
        if (!ignoreCooldown && now < recoveryAllowedAt) return
        LogUtils.d("requestPrivilegeRecovery: 尝试重新连接特权服务")
        val serverInfo = PrivilegeUi.startSilently(gkdPrivilegeUiConfig)
        if (serverInfo == null && PrivilegeUi.desiredEnabled.value) {
            recoveryAllowedAt = now + RECOVERY_COOLDOWN_MILLIS
            LogUtils.d("requestPrivilegeRecovery: 失败，${RECOVERY_COOLDOWN_MILLIS}ms 内不再尝试")
        }
        serverInfo
    } ?: return
    if (privilegeContextFlow.value?.serverInfo != server) {
        updatePrivilegeContext(server, recovering = true)
    }
}

suspend fun clearPrivilegeRecoveryCooldown() {
    recoveryMutex.withLock { recoveryAllowedAt = 0L }
}
