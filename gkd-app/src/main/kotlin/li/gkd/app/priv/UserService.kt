@file:Suppress("CAST_NEVER_SUCCEEDS")

package li.gkd.app.priv

import li.gkd.aidl.IInstallResultListener
import li.gkd.aidl.IUserService
import android.content.pm.IPackageManager
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageInstallerSessionHidden
import android.content.pm.PackageInstallerSessionParamsHidden
import android.content.pm.PackageManagerHidden
import android.content.Intent
import android.content.IntentSender
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.ServiceManager
import android.os.ServiceSpecificException
import androidx.annotation.Keep
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import li.gkd.app.META
import li.gkd.app.MainActivity
import li.gkd.app.util.AndroidTarget
import java.util.concurrent.ConcurrentHashMap

private const val SCREENSHOT_ERROR_CODE = 1
private const val INSTALL_RESULT_SENDER_ERROR_CODE = 2
private const val INSTALL_CREATE_SESSION_ERROR_CODE = 5
private const val INSTALL_WRITE_SESSION_ERROR_CODE = 6
private const val INSTALL_COMMIT_SESSION_ERROR_CODE = 7
private const val INSTALL_QUERY_SESSION_ERROR_CODE = 8
private const val INSTALL_ABANDON_SESSION_ERROR_CODE = 9
private const val MAX_SCREENSHOT_ERROR_LENGTH = 16_384

private const val MAX_INSTALL_APK_SIZE = 512L * 1024L * 1024L

/** Stable integer states returned by IUserService.inspectInstallSession. */
internal object InstallSessionServerState {
    const val UNKNOWN = 0
    const val PRE_COMMIT = 1
    const val COMMITTING = 2
}

private enum class InstallSessionStage {
    Created,
    Writing,
    Written,
    Broken,
    Committing,
    Committed,
    Abandoning,
}

private data class ServerInstallSession(
    val callingUid: Int,
    val userId: Int,
    val apkSize: Long,
    val apkSha256: String,
    val installerPackage: String,
    var stage: InstallSessionStage = InstallSessionStage.Created,
)

@Keep
class UserService : IUserService.Stub() {
    private val installSessions = ConcurrentHashMap<Int, ServerInstallSession>()

    override fun takeScreenshot(crop: Rect, rotation: Int): Bitmap? {
        return try {
            CompatScreenshot.captureBySurfaceControl(crop, rotation)
        } catch (e: VirtualMachineError) {
            throw e
        } catch (e: ThreadDeath) {
            throw e
        } catch (e: Throwable) {
            throw ServiceSpecificException(
                SCREENSHOT_ERROR_CODE,
                e.stackTraceToString().take(MAX_SCREENSHOT_ERROR_LENGTH),
            )
        }
    }

    override fun createInstallResultSender(
        launchIntent: Intent,
        callingPackage: String,
        userId: Int,
        listener: IInstallResultListener,
    ): IntentSender = installRpc(INSTALL_RESULT_SENDER_ERROR_CODE) {
        val callingUid = Binder.getCallingUid()
        validateInstallResultSenderRequest(callingUid, launchIntent, callingPackage, userId)
        withClearedCallingIdentity {
            InstallRestartReceiver(launchIntent, callingPackage, userId, listener).intentSender()
        }
    }

    override fun createInstallSessionResultSender(
        sessionId: Int,
        launchIntent: Intent,
        callingPackage: String,
        userId: Int,
        listener: IInstallResultListener,
    ): IntentSender = installRpc(INSTALL_RESULT_SENDER_ERROR_CODE) {
        val callingUid = Binder.getCallingUid()
        val record = requireInstallSession(callingUid, sessionId, userId)
        validateInstallResultSenderRequest(callingUid, launchIntent, callingPackage, userId)
        require(callingPackage == record.installerPackage) { "Installer attribution changed" }
        synchronized(record) {
            check(record.stage == InstallSessionStage.Written) { "Install session is not ready for a result receiver" }
        }
        val trackedListener = object : IInstallResultListener.Stub() {
            override fun onResult(result: Intent) {
                if (isTerminalInstallStatus(result.getIntExtra(PackageInstaller.EXTRA_STATUS, Int.MIN_VALUE))) {
                    synchronized(record) {
                        if (record.stage == InstallSessionStage.Committing ||
                            record.stage == InstallSessionStage.Committed
                        ) {
                            installSessions.remove(sessionId, record)
                        }
                    }
                }
                listener.onResult(result)
            }
        }
        withClearedCallingIdentity {
            InstallRestartReceiver(launchIntent, callingPackage, userId, trackedListener).intentSender()
        }
    }

    override fun createInstallSession(
        packageName: String,
        apkSize: Long,
        apkSha256: String,
        installerPackage: String,
        sessionInstallerPackage: String,
        marketPackage: String?,
        userId: Int,
    ): Int = installRpc(INSTALL_CREATE_SESSION_ERROR_CODE) {
        val callingUid = Binder.getCallingUid()
        enforceInstallCaller(callingUid, userId)
        require(packageName == META.appId) { "Unexpected install package" }
        requireInstallSize(apkSize)
        requireInstallDigest(apkSha256)
        requireInstallPackageName(installerPackage)
        validateInstallerPackage(installerPackage)
        marketPackage?.let(::requireInstallPackageName)
        validateMarketPackage(marketPackage, userId)
        require(sessionInstallerPackage == installerPackage || sessionInstallerPackage == marketPackage) {
            "Unexpected installer attribution"
        }

        withClearedCallingIdentity {
            val installer = requireNotNull(privilegedPackageManager().packageInstaller) {
                "Package installer unavailable"
            }
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(META.appId)
                setSize(apkSize)
                val hidden = this as PackageInstallerSessionParamsHidden
                hidden.installFlags = hidden.installFlags or PackageManagerHidden.INSTALL_REPLACE_EXISTING
                if (AndroidTarget.P) hidden.installerPackageName = marketPackage
                if (AndroidTarget.S) {
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
            }
            val sessionId = if (AndroidTarget.S) {
                installer.createSession(params, sessionInstallerPackage, null, userId)
            } else {
                installer.createSession(params, sessionInstallerPackage, userId)
            }
            val record = ServerInstallSession(callingUid, userId, apkSize, apkSha256.lowercase(), installerPackage)
            check(installSessions.putIfAbsent(sessionId, record) == null) {
                "Install session ID is already active"
            }
            sessionId
        }
    }

    override fun writeInstallSession(sessionId: Int, apkFd: ParcelFileDescriptor) {
        try {
            installRpc(INSTALL_WRITE_SESSION_ERROR_CODE) {
                val caller = Binder.getCallingUid()
                val record = requireInstallSession(caller, sessionId)
                synchronized(record) {
                    check(record.stage == InstallSessionStage.Created) { "Install session is not writable" }
                    record.stage = InstallSessionStage.Writing
                }
                try {
                    withClearedCallingIdentity {
                        val installer = requireNotNull(privilegedPackageManager().packageInstaller) {
                            "Package installer unavailable"
                        }
                        val sessionBinder = requireNotNull(installer.openSession(sessionId)) {
                            "Install session unavailable"
                        }
                        (PackageInstallerSessionHidden(sessionBinder) as PackageInstaller.Session).use { session ->
                            session.openWrite("base.apk", 0, record.apkSize).use { output ->
                                ParcelFileDescriptor.AutoCloseInputStream(apkFd).use { input ->
                                    InstallApkPayloadTransfer.copyAndVerify(
                                        input = input,
                                        output = output,
                                        expectedSize = record.apkSize,
                                        expectedSha256 = record.apkSha256,
                                    )
                                }
                                session.fsync(output)
                            }
                        }
                    }
                    synchronized(record) {
                        check(record.stage == InstallSessionStage.Writing) { "Install session state changed" }
                        record.stage = InstallSessionStage.Written
                    }
                } catch (error: Throwable) {
                    synchronized(record) {
                        if (record.stage == InstallSessionStage.Writing) record.stage = InstallSessionStage.Broken
                    }
                    throw error
                }
            }
        } finally {
            runCatching { apkFd.close() }
        }
    }

    override fun commitInstallSession(sessionId: Int, statusReceiver: IntentSender) {
        installRpc(INSTALL_COMMIT_SESSION_ERROR_CODE) {
            val caller = Binder.getCallingUid()
            val record = requireInstallSession(caller, sessionId)
            withClearedCallingIdentity {
                val installer = requireNotNull(privilegedPackageManager().packageInstaller) {
                    "Package installer unavailable"
                }
                val sessionBinder = requireNotNull(installer.openSession(sessionId)) {
                    "Install session unavailable"
                }
                (PackageInstallerSessionHidden(sessionBinder) as PackageInstaller.Session).use { session ->
                    synchronized(record) {
                        check(record.stage == InstallSessionStage.Written) { "Install session is not ready to commit" }
                        // Set this immediately before the system Binder call. Failures while opening the
                        // session remain pre-commit and may be safely abandoned; after this transition an
                        // exception does not prove that system_server did not receive commit.
                        record.stage = InstallSessionStage.Committing
                    }
                    session.commit(statusReceiver)
                }
            }
            synchronized(record) {
                if (record.stage == InstallSessionStage.Committing) record.stage = InstallSessionStage.Committed
            }
        }
    }

    override fun inspectInstallSession(sessionId: Int, userId: Int): Int =
        installRpc(INSTALL_QUERY_SESSION_ERROR_CODE) {
            val caller = Binder.getCallingUid()
            enforceInstallCaller(caller, userId)
            val record = installSessions[sessionId]
            if (record != null) {
                if (record.callingUid != caller || record.userId != userId) {
                    throw SecurityException("Install session owner mismatch")
                }
                synchronized(record) {
                    when (record.stage) {
                        InstallSessionStage.Created,
                        InstallSessionStage.Written,
                        InstallSessionStage.Broken -> InstallSessionServerState.PRE_COMMIT
                        InstallSessionStage.Committing,
                        InstallSessionStage.Committed -> InstallSessionServerState.COMMITTING
                        InstallSessionStage.Writing,
                        InstallSessionStage.Abandoning -> InstallSessionServerState.UNKNOWN
                    }
                }
            } else {
                withClearedCallingIdentity {
                    val info = privilegedPackageManager().packageInstaller?.getSessionInfo(sessionId)
                    if (info?.appPackageName == META.appId) {
                        // A surviving system session without its owner record has an unknown commit state.
                        InstallSessionServerState.COMMITTING
                    } else {
                        InstallSessionServerState.UNKNOWN
                    }
                }
            }
        }

    override fun abandonInstallSession(sessionId: Int, userId: Int): Boolean =
        installRpc(INSTALL_ABANDON_SESSION_ERROR_CODE) {
            val caller = Binder.getCallingUid()
            enforceInstallCaller(caller, userId)
            val record = installSessions[sessionId] ?: return@installRpc false
            if (record.callingUid != caller || record.userId != userId) return@installRpc false
            val previousStage = synchronized(record) {
                if (record.stage !in setOf(InstallSessionStage.Created, InstallSessionStage.Written, InstallSessionStage.Broken)) {
                    return@installRpc false
                }
                record.stage.also { record.stage = InstallSessionStage.Abandoning }
            }
            try {
                withClearedCallingIdentity {
                    val installer = requireNotNull(privilegedPackageManager().packageInstaller) {
                        "Package installer unavailable"
                    }
                    val info = installer.getSessionInfo(sessionId)
                    if (info == null) {
                        // The server record proves this session never entered commit. Absence therefore
                        // confirms that there is nothing left to abandon and makes pre-commit fallback safe.
                        installSessions.remove(sessionId, record)
                        true
                    } else if (info.appPackageName != META.appId) {
                        false
                    } else {
                        installer.abandonSession(sessionId)
                        true
                    }
                }.also { abandoned ->
                    if (abandoned) installSessions.remove(sessionId, record)
                    else synchronized(record) { if (record.stage == InstallSessionStage.Abandoning) record.stage = previousStage }
                }
            } catch (error: Throwable) {
                synchronized(record) { if (record.stage == InstallSessionStage.Abandoning) record.stage = previousStage }
                throw error
            }
        }

    private fun requireInstallSession(
        callingUid: Int,
        sessionId: Int,
        requestedUserId: Int? = null,
    ): ServerInstallSession {
        val record = installSessions[sessionId] ?: throw IllegalArgumentException("Unknown install session")
        if (record.callingUid != callingUid || (requestedUserId != null && record.userId != requestedUserId)) {
            throw SecurityException("Install session owner mismatch")
        }
        enforceInstallCaller(callingUid, record.userId)
        return record
    }

    private fun validateInstallResultSenderRequest(
        callingUid: Int,
        launchIntent: Intent,
        callingPackage: String,
        userId: Int,
    ) {
        enforceInstallCaller(callingUid, userId)
        validateInstallerPackage(callingPackage)
        require(launchIntent.component?.packageName == META.appId) {
            "Install result activity must belong to the owning application"
        }
        require(launchIntent.component?.className == MainActivity::class.java.name) {
            "Install result activity must reopen the main activity"
        }
        require(launchIntent.selector == null) { "Install result activity selector is not allowed" }
    }

    private fun validateInstallerPackage(installerPackage: String) {
        requireInstallPackageName(installerPackage)
        val serverUid = Process.myUid()
        val expectedPackages = if (serverUid == 0 || serverUid == Process.SHELL_UID) {
            setOf("com.android.shell")
        } else {
            withClearedCallingIdentity {
                privilegedPackageManager().getPackagesForUid(serverUid).orEmpty().toSet()
            }
        }
        require(installerPackage in expectedPackages) { "Installer package does not match the privileged service" }
    }

    private fun validateMarketPackage(marketPackage: String?, userId: Int) {
        if (marketPackage == null) return
        val application = withClearedCallingIdentity {
            privilegedPackageManager().getApplicationInfo(marketPackage, 0L, userId)
        }
        val systemFlags = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
        require(application.enabled && application.flags and systemFlags != 0) {
            "Market package must be an enabled system application"
        }
    }

    override fun destroy() = Unit
}

/** Stream the exact APK payload into a privileged install session and reject short/long or changed data. */
internal object InstallApkPayloadTransfer {
    fun copyAndVerify(input: InputStream, output: OutputStream, expectedSize: Long, expectedSha256: String): Long {
        requireInstallSize(expectedSize)
        requireInstallDigest(expectedSha256)
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        val buffer = ByteArray(64 * 1024)
        while (true) {
            var count = input.read(buffer)
            if (count < 0) break
            if (count == 0) {
                val singleByte = input.read()
                if (singleByte < 0) break
                buffer[0] = singleByte.toByte()
                count = 1
            }
            if (count.toLong() > expectedSize - total) throw IOException("APK stream exceeds declared size")
            digest.update(buffer, 0, count)
            output.write(buffer, 0, count)
            total += count
        }
        if (total != expectedSize) throw EOFException("APK stream ended before declared size")
        val expected = expectedSha256.hexBytes()
        if (!MessageDigest.isEqual(digest.digest(), expected)) throw IOException("APK stream digest mismatch")
        return total
    }
}

internal fun isTerminalInstallStatus(status: Int): Boolean = when (status) {
    PackageInstaller.STATUS_SUCCESS,
    PackageInstaller.STATUS_FAILURE,
    PackageInstaller.STATUS_FAILURE_BLOCKED,
    PackageInstaller.STATUS_FAILURE_ABORTED,
    PackageInstaller.STATUS_FAILURE_INVALID,
    PackageInstaller.STATUS_FAILURE_CONFLICT,
    PackageInstaller.STATUS_FAILURE_STORAGE,
    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE,
    PackageInstaller.STATUS_FAILURE_TIMEOUT -> true
    else -> false
}

private fun requireInstallSize(size: Long) {
    require(size in 1..MAX_INSTALL_APK_SIZE) { "APK size is outside the allowed range" }
}

private fun requireInstallDigest(sha256: String) {
    require(sha256.matches(Regex("[a-fA-F0-9]{64}"))) { "APK digest is invalid" }
}

private fun String.hexBytes(): ByteArray = ByteArray(length / 2) { index ->
    substring(index * 2, index * 2 + 2).toInt(16).toByte()
}

private fun requireInstallPackageName(packageName: String) {
    require(packageName.length <= 255 && packageName.matches(Regex("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)+"))) {
        "Installer package name is invalid"
    }
}

private fun privilegedPackageManager(): IPackageManager =
    IPackageManager.Stub.asInterface(requireNotNull(ServiceManager.getService("package")) {
        "Package manager service unavailable"
    })

private fun enforceInstallCaller(callingUid: Int, userId: Int) {
    if (userId < 0) throw SecurityException("Invalid Android user")
    val serverUid = Process.myUid()
    val localPrivilegedCaller = callingUid == serverUid && (serverUid == 0 || serverUid == Process.SHELL_UID)
    if (localPrivilegedCaller) return
    val identity = Binder.clearCallingIdentity()
    try {
        val callerPackages = privilegedPackageManager().getPackagesForUid(callingUid).orEmpty()
        val callerUser = android.os.UserHandle.getUserHandleForUid(callingUid).hashCode()
        if (META.appId !in callerPackages || callerUser != userId) {
            throw SecurityException("APK install caller is not the owning application")
        }
    } finally {
        Binder.restoreCallingIdentity(identity)
    }
}

private inline fun <T> withClearedCallingIdentity(block: () -> T): T {
    val identity = Binder.clearCallingIdentity()
    return try { block() } finally { Binder.restoreCallingIdentity(identity) }
}

private inline fun <T> installRpc(errorCode: Int, block: () -> T): T = try {
    block()
} catch (error: VirtualMachineError) {
    throw error
} catch (error: ThreadDeath) {
    throw error
} catch (error: Throwable) {
    // Never send a stack trace or low-level system error text across the privileged Binder boundary.
    val message = if (error is SecurityException) "APK install caller rejected" else "Privileged APK install operation failed"
    throw ServiceSpecificException(errorCode, message)
}
