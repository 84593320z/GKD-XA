package li.gkd.app.priv

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import li.gkd.aidl.IInstallResultListener
import li.gkd.aidl.IUserService
import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.IAccessibilityServiceClient
import android.app.AppOpsManager
import android.app.AppOpsManagerHidden
import android.content.ComponentName
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageInfo
import android.graphics.Bitmap
import android.os.DeadObjectException
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import com.hjq.permissions.permission.dangerous.GetInstalledAppsPermission
import li.gkd.app.META
import li.gkd.app.MainActivity
import li.gkd.app.app
import li.gkd.app.data.UserInfo
import li.gkd.app.permission.AndroidPermissions
import li.gkd.app.permission.PermissionStates
import li.gkd.app.util.AndroidTarget
import li.gkd.app.util.LogUtils
import priv.kit.core.Privilege
import priv.kit.core.PrivilegeServerInfo
import priv.kit.core.PrivilegeUserServiceConnection
import priv.kit.core.command.PrivilegeCommand

/** The backend may silently skip grants. Only a system permission check can clear this failure. */
internal class PrivilegeSelfGrants(private val writeGranted: () -> Boolean) {
    private enum class WriteFailure { Missing, Check, Root, Shell, ShellExit, Timeout }

    private val writeMutex = Mutex()
    private var attempted = false
    private var writeFailure: WriteFailure? = null
    private var otherFailures: List<String> = emptyList()

    @Volatile
    var failures: List<String> = emptyList()
        private set

    fun refresh(restricted: Boolean, grant: () -> List<String>): List<String> {
        // Restricted servers intentionally skip app ops and optional permissions. WRITE_SECURE_SETTINGS
        // remains required, including after the one fallback attempt has already been consumed.
        otherFailures = if (restricted) emptyList() else grant()
        verify(writeFailure ?: WriteFailure.Missing)
        return failures
    }

    private fun verify(ifMissing: WriteFailure): Boolean {
        writeFailure = try {
            if (writeGranted()) null else ifMissing
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            WriteFailure.Check
        }
        failures = writeFailure?.let { otherFailures + "WRITE_SECURE_SETTINGS:${it.name}" } ?: otherFailures
        return writeFailure == null
    }

    suspend fun ensureWrite(root: Boolean, timeoutMillis: Long = 5_000L, grant: suspend () -> Int) {
        writeMutex.withLock {
            if (verify(writeFailure ?: WriteFailure.Missing) || attempted) return
            attempted = true
            val failure = try {
                when (withTimeout(timeoutMillis) { grant() }) {
                    0 -> WriteFailure.Missing
                    else -> WriteFailure.ShellExit
                }
            } catch (error: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                WriteFailure.Timeout
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                if (root) WriteFailure.Root else WriteFailure.Shell
            }
            verify(failure)
        }
    }
}

class PrivilegeContext private constructor(
    val serverInfo: PrivilegeServerInfo,
    private val userServiceConnection: PrivilegeUserServiceConnection,
) {
    val serverLifecycleBinder = serverInfo.lifecycleBinder
    val installCallbackBinder: IBinder get() = userServiceConnection.binder
    private val packageManager = CompatPackageManager()
    private val userManager = CompatUserManager()
    private val activityManager = CompatActivityManager()
    private val appOpsService = CompatAppOpsService()
    private val inputManager = CompatInputManager()
    private val a11yManager = CompatAccessibilityManager()
    private val wmManager = CompatWindowManager()
    private val userService = IUserService.Stub.asInterface(userServiceConnection.binder)
    private var taskStackListenerRegistered = false
    private val selfGrants = PrivilegeSelfGrants { app.checkGrantedPermission(Manifest.permission.WRITE_SECURE_SETTINGS) }

    /**
     * 为特权安装创建结果回调 sender（上游 8225f46a）：安装成功后由服务端进程里的
     * InstallRestartReceiver 用它拉起 MainActivity 并把结果回传给 listener。
     */
    fun createInstallResultSender(
        callingPackage: String,
        listener: IInstallResultListener,
    ): IntentSender =
        userService.createInstallResultSender(
            Intent.makeRestartActivityTask(
                ComponentName(META.appId, MainActivity::class.java.name),
            ),
            callingPackage,
            currentUserId,
            listener,
        )

    fun createInstallSession(
        packageName: String,
        apkSize: Long,
        apkSha256: String,
        installerPackage: String,
        sessionInstallerPackage: String,
        marketPackage: String?,
    ): Int = userService.createInstallSession(
        packageName,
        apkSize,
        apkSha256,
        installerPackage,
        sessionInstallerPackage,
        marketPackage,
        currentUserId,
    )

    fun writeInstallSession(sessionId: Int, apkFd: ParcelFileDescriptor) {
        userService.writeInstallSession(sessionId, apkFd)
    }

    fun commitInstallSession(sessionId: Int, statusReceiver: IntentSender) {
        userService.commitInstallSession(sessionId, statusReceiver)
    }

    fun inspectInstallSession(sessionId: Int): Int =
        userService.inspectInstallSession(sessionId, currentUserId)

    fun abandonInstallSession(sessionId: Int): Boolean =
        userService.abandonInstallSession(sessionId, currentUserId)

    fun createInstallSessionResultSender(
        sessionId: Int,
        callingPackage: String,
        listener: IInstallResultListener,
    ): IntentSender = userService.createInstallSessionResultSender(
        sessionId,
        Intent.makeRestartActivityTask(
            ComponentName(META.appId, MainActivity::class.java.name),
        ),
        callingPackage,
        currentUserId,
        listener,
    )

    private suspend fun initialize() {
        activityManager.value.registerTaskStackListener(CompatTaskStackListener)
        taskStackListenerRegistered = true
        grantSelf()
        ensureWriteSecureSettings()
    }

    suspend fun destroy() {
        try {
            if (taskStackListenerRegistered && Privilege.pingServer()) {
                try {
                    activityManager.value.unregisterTaskStackListener(CompatTaskStackListener)
                } catch (e: DeadObjectException) {
                    // ping 之后服务端仍可能先死，清理阶段遇到死 Binder 忽略即可，
                    // 别让它掩盖 create() 清理路径上的原始异常（对齐上游 d3ad0521）
                    LogUtils.d(e, "destroy: unregisterTaskStackListener 时特权服务已死亡，忽略")
                }
                taskStackListenerRegistered = false
            }
        } finally {
            try {
                userServiceConnection.unbind()
            } catch (e: DeadObjectException) {
                LogUtils.d(e, "destroy: unbind 时特权服务已死亡，忽略")
            }
        }
    }

    internal val grantFeedback = PrivilegeGrantFeedback()

    val selfGrantFailures: List<String> get() = selfGrants.failures

    fun grantSelf(): List<String> = selfGrants.refresh(Privilege.isPermissionRestricted()) {
        val failures = mutableListOf<String>()
        fun attempt(label: String, action: () -> Unit) {
            try {
                action()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                LogUtils.d("grantSelf failed: $label")
                // The fallback and its verification own this permission's final outcome.
                if (label != Manifest.permission.WRITE_SECURE_SETTINGS) failures += label
            }
        }
        listOf(
            "POST_NOTIFICATION" to AppOpsManagerHidden.OP_POST_NOTIFICATION,
            "SYSTEM_ALERT_WINDOW" to AppOpsManagerHidden.OP_SYSTEM_ALERT_WINDOW,
        ).forEach { (label, code) -> attempt(label) { setAllowSelfMode(code) } }
        if (AndroidTarget.Q) attempt("ACCESS_ACCESSIBILITY") {
            setAllowSelfMode(AppOpsManagerHidden.OP_ACCESS_ACCESSIBILITY)
        }
        if (AndroidTarget.TIRAMISU) attempt("ACCESS_RESTRICTED_SETTINGS") {
            setAllowSelfMode(AppOpsManagerHidden.OP_ACCESS_RESTRICTED_SETTINGS)
        }
        if (AndroidTarget.UPSIDE_DOWN_CAKE) attempt("FOREGROUND_SERVICE_SPECIAL_USE") {
            setAllowSelfMode(AppOpsManagerHidden.OP_FOREGROUND_SERVICE_SPECIAL_USE)
        }
        val permissions = buildList {
            if (!PermissionStates.queryPackages.value) add(GetInstalledAppsPermission.PERMISSION_NAME)
            add(PermissionStates.Manifest_permission_GET_APP_OPS_STATS)
            add(Manifest.permission.WRITE_SECURE_SETTINGS)
            if (!AndroidTarget.Q) addAll(AndroidPermissions.legacyStorage)
            if (AndroidTarget.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
            if (AndroidTarget.CINNAMON_BUN) add(Manifest.permission.ACCESS_LOCAL_NETWORK)
        }
        permissions.forEach { permission ->
            attempt(permission) { grantSelfPermission(permission) }
        }
        failures.toList()
    }

    /**
     * priv-kit 在「服务端不是 root 且没有 GRANT_RUNTIME_PERMISSIONS」时会跳过授权
     * （Privilege.grantRuntimePermissionForRuntime 直接 return false），Shizuku / ADB 启动的
     * 服务端正好落在这一支，于是 grantSelf() 拿不到 WRITE_SECURE_SETTINGS。
     *
     * 这里改成让特权服务执行一条 pm grant：shell 自己持有 GRANT_RUNTIME_PERMISSIONS，
     * 该权限一旦授予会持久化，后续开机自愈不再依赖特权服务在线。
     */
    suspend fun ensureWriteSecureSettings() {
        val permission = Manifest.permission.WRITE_SECURE_SETTINGS
        val root = serverInfo.uid == 0
        selfGrants.ensureWrite(root) {
            if (root) {
                Privilege.grantRuntimePermission(
                    packageName = META.appId,
                    permissionName = permission,
                )
                0
            } else {
                val process = Privilege.startCommand(
                    PrivilegeCommand(listOf("pm", "grant", META.appId, permission))
                )
                try {
                    process.awaitResult().exitCode
                } finally {
                    process.close()
                }
            }
        }
    }

    fun startForegroundService(intent: Intent) {
        // 被启动的服务必须设置 android:exported="true"
        // https://github.com/android-cs/16/blob/main/services/core/java/com/android/server/am/ActivityManagerShellCommand.java#L982
        activityManager.startService(
            intent = intent,
            requireForeground = true,
            callingPackage = "com.android.shell",
            callingFeatureId = null,
        )
    }

    fun topTask() = activityManager.getTasks().firstOrNull()
    fun topCpn() = topTask()?.topActivity

    fun getUsers(excludeDying: Boolean = true): List<UserInfo> {
        return userManager.getUsers(excludeDying)
    }

    fun getInstalledPackagesAsUser(
        flags: Int,
        userId: Int = currentUserId,
    ): List<PackageInfo> {
        return packageManager.appPackageManager.getInstalledPackagesAsUser(flags, userId)
    }

    fun tap(x: Float, y: Float, duration: Long = 0): Boolean {
        return inputManager.tap(x, y, duration)
    }

    fun swipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        duration: Long,
    ): Boolean {
        return inputManager.swipe(x1, y1, x2, y2, duration)
    }

    fun keyevent(keyCode: Int): Boolean {
        return inputManager.keyevent(keyCode)
    }

    fun registerUiTestAutomationService(
        owner: IBinder,
        client: IAccessibilityServiceClient,
        info: AccessibilityServiceInfo,
        userId: Int,
        flags: Int,
    ) {
        a11yManager.registerUiTestAutomationService(owner, client, info, userId, flags)
    }

    fun unregisterUiTestAutomationService(client: IAccessibilityServiceClient) {
        a11yManager.value.unregisterUiTestAutomationService(client)
    }

    fun isUiAutomationRunning(): Boolean = a11yManager.isUiAutomationRunning()

    fun isRotationFrozen(): Boolean = wmManager.value.isRotationFrozen

    fun getDefaultDisplayRotation(): Int = wmManager.value.defaultDisplayRotation

    fun freezeRotation(rotation: Int, caller: String) {
        wmManager.freezeRotation(rotation, caller)
    }

    fun thawRotation(caller: String) {
        wmManager.thawRotation(caller)
    }

    fun isFocusedWindowSecure(appId: String): Boolean? {
        return wmManager.isFocusedWindowSecure(appId)
    }

    fun screenshot(): Bitmap? {
        return CompatScreenshot.capture(app, wmManager.value, userService)
    }

    private fun setAllowSelfMode(code: Int) {
        val mode = appOpsService.value.checkOperation(code, Process.myUid(), META.appId)
        if (mode != AppOpsManager.MODE_ALLOWED) {
            appOpsService.value.setMode(
                code,
                Process.myUid(),
                META.appId,
                AppOpsManager.MODE_ALLOWED,
            )
        }
    }

    private fun grantSelfPermission(name: String) {
        if (app.checkGrantedPermission(name)) return
        Privilege.grantRuntimePermission(
            packageName = META.appId,
            permissionName = name,
        )
    }

    companion object {
        suspend fun create(
            serverInfo: PrivilegeServerInfo,
            userServiceConnection: PrivilegeUserServiceConnection,
        ): PrivilegeContext {
            var context: PrivilegeContext? = null
            try {
                context = PrivilegeContext(serverInfo, userServiceConnection)
                context.initialize()
                return context
            } catch (e: Throwable) {
                try {
                    withContext(NonCancellable) {
                        if (context == null) {
                            userServiceConnection.unbind()
                        } else {
                            context.destroy()
                        }
                    }
                } catch (cleanupError: Throwable) {
                    e.addSuppressed(cleanupError)
                }
                throw e
            }
        }
    }
}
