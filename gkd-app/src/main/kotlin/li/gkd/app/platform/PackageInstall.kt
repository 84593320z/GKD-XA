@file:Suppress("CAST_NEVER_SUCCEEDS")

package li.gkd.app.platform

import android.Manifest
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.core.content.IntentCompat
import androidx.core.content.pm.PackageInfoCompat
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import li.gkd.aidl.IInstallResultListener
import li.gkd.app.app
import li.gkd.app.priv.InstallCompletion
import li.gkd.app.priv.InstallEvent
import li.gkd.app.priv.InstallSessionCallback
import li.gkd.app.priv.InstallSessionHandle
import li.gkd.app.priv.InstallSessionRegistry
import li.gkd.app.priv.InstallSessionTerminal
import li.gkd.app.priv.InstallSessionServerState
import li.gkd.app.priv.PrivilegeOwnerLifecycle
import li.gkd.app.util.UpdateApkIdentity
import li.gkd.app.util.validateUpdateApkIdentity
import java.security.MessageDigest
import li.gkd.app.priv.currentUserId
import li.gkd.app.priv.privilegeContextFlow
import li.gkd.app.util.AndroidTarget
import priv.kit.core.Privilege

/**
 * 特权静默安装更新（移植上游 8225f46a 的 PackageInstall.android）：
 * 借特权服务的 INSTALL_PACKAGES 权限走 IPackageInstaller 写会话安装，
 * 安装成功后由服务端里的 InstallRestartReceiver 拉回 MainActivity。
 * 调用前用 [hasPrivilegedInstallCapability] 判断，不满足时走系统安装器兜底。
 */
fun hasPrivilegedInstallCapability(): Boolean =
    try {
        privilegeContextFlow.value != null &&
            Privilege.checkServerPermission(Manifest.permission.INSTALL_PACKAGES) ==
            PackageManager.PERMISSION_GRANTED
    } catch (_: Exception) {
        false
    }

private fun systemAppMarketPackage(): String? {
    val manager = app.packageManager
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MARKET)
    val candidates =
        manager
            .queryIntentActivities(intent, 0)
            .mapNotNull { result ->
                val activity = result.activityInfo
                val info = activity.applicationInfo
                activity.packageName.takeIf {
                    activity.enabled &&
                        activity.exported &&
                        info.enabled &&
                        info.flags and
                            (ApplicationInfo.FLAG_SYSTEM or
                                ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                }
            }
            .toSet()
    if (candidates.size <= 1) return candidates.singleOrNull()
    // Resolve the user's default only if it is one of the preinstalled market candidates.
    return manager
        .resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        ?.activityInfo
        ?.packageName
        ?.takeIf { it in candidates }
}

private const val INSTALL_RESULT_TIMEOUT_MILLIS = 2 * 60 * 1000L
private val installMutex = Mutex()
internal val updateInstallSessions = InstallSessionRegistry(PrivilegeOwnerLifecycle::setUpdateInstallationActive)

internal data class VerifiedUpdateApk(val identity: UpdateApkIdentity, val sha256: String)
internal sealed interface PrivilegedInstallResult {
    data object Installed : PrivilegedInstallResult
    data class Failed(val canUseSystemInstaller: Boolean, val message: String) : PrivilegedInstallResult
}

internal sealed interface InstallReconciliation {
    data object PreCommit : InstallReconciliation
    data object Installed : InstallReconciliation
    data class Pending(val serverState: Int?) : InstallReconciliation
}

/** A post-commit RPC failure is ambiguous until the installed package identity proves success. */
internal fun classifyInstallReconciliation(
    commitStarted: Boolean,
    installedIdentityMatches: Boolean,
    serverState: Int?,
): InstallReconciliation = when {
    installedIdentityMatches -> InstallReconciliation.Installed
    !commitStarted -> InstallReconciliation.PreCommit
    // The server records this transition before calling system_server. A reported pre-commit
    // state therefore proves the commit RPC never crossed that boundary.
    serverState == InstallSessionServerState.PRE_COMMIT -> InstallReconciliation.PreCommit
    else -> InstallReconciliation.Pending(serverState)
}

/** A system-installer fallback is safe only after a confirmed pre-commit abandon or terminal failure. */
internal fun canFallbackToSystemInstaller(
    commitStarted: Boolean,
    terminalFailure: Boolean,
    preCommitAbandoned: Boolean,
): Boolean = terminalFailure || preCommitAbandoned

@Suppress("DEPRECATION")
private fun PackageInfo.updateIdentity(): UpdateApkIdentity {
    // Requiring the current signer set is deliberately conservative: an unrecognised rotation
    // needs a separately reviewed trust migration, never trust a tag/download URL instead.
    val signers = if (AndroidTarget.P) signingInfo?.apkContentsSigners else signatures
    return UpdateApkIdentity(
        packageName = packageName,
        versionCode = PackageInfoCompat.getLongVersionCode(this),
        versionName = versionName,
        signerSha256 = signers.orEmpty().map { signature ->
            MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }.toSet(),
    )
}

@Suppress("DEPRECATION")
internal fun verifyUpdatePackage(file: File, expectedVersionCode: Int?, expectedVersionName: String): VerifiedUpdateApk {
    require(file.isFile && file.length() > 0) { "更新包文件不存在或为空" }
    val digestBefore = sha256File(file)
    val flags = if (AndroidTarget.P) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    val archive = requireNotNull(app.packageManager.getPackageArchiveInfo(file.absolutePath, flags)) {
        "无法读取更新包元数据或签名"
    }.updateIdentity()
    val installed = app.packageManager.getPackageInfo(app.packageName, flags).updateIdentity()
    val digestAfter = sha256File(file)
    require(digestBefore == digestAfter) { "更新包在验证期间发生变化" }
    return VerifiedUpdateApk(
        validateUpdateApkIdentity(archive, installed, expectedVersionCode, expectedVersionName),
        digestAfter,
    )
}

private fun sha256File(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (count > 0) digest.update(buffer, 0, count)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

internal suspend fun installPackagePrivileged(
    file: File,
    verified: VerifiedUpdateApk,
): PrivilegedInstallResult = withContext(Dispatchers.IO) {
    installMutex.withLock {
        if (updateInstallSessions.hasPendingInstallations) {
            return@withLock PrivilegedInstallResult.Failed(false, "上次安装结果尚未确认，请等待系统完成后检查应用版本")
        }
        // Recheck the actual APK immediately before sending bytes to the privileged process.
        require(verifyUpdatePackage(file, null, requireNotNull(verified.identity.versionName)) == verified)
        val context = privilegeContextFlow.value
            ?: return@withLock PrivilegedInstallResult.Failed(true, "特权服务未连接")
        if (!hasPrivilegedInstallCapability()) {
            return@withLock PrivilegedInstallResult.Failed(true, "特权服务没有 INSTALL_PACKAGES 权限")
        }
        var sessionId: Int? = null
        var commitStarted = false
        var sessionHandle: InstallSessionHandle? = null
        val completion = InstallCompletion<Intent>()
        val linkedBinders = mutableListOf<IBinder>()
        val deathRecipient = IBinder.DeathRecipient { completion.disconnected() }

        fun abandonUncommitted(): Boolean {
            if (sessionId == null) return true
            return runCatching { context.abandonInstallSession(requireNotNull(sessionId)) }.getOrDefault(false)
        }

        fun terminalResult(): PrivilegedInstallResult? = when (val terminal = sessionHandle?.terminal) {
            InstallSessionTerminal.Success -> PrivilegedInstallResult.Installed
            is InstallSessionTerminal.Failure -> PrivilegedInstallResult.Failed(
                canFallbackToSystemInstaller(commitStarted = true, terminalFailure = true, preCommitAbandoned = false),
                terminal.message,
            )
            null -> null
        }

        fun reconcile(message: String): PrivilegedInstallResult {
            terminalResult()?.let { return it }
            val installedIdentityMatches = runCatching {
                @Suppress("DEPRECATION")
                val flags = if (AndroidTarget.P) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
                app.packageManager.getPackageInfo(app.packageName, flags).updateIdentity()
            }.getOrNull() == verified.identity
            val serverState = if (commitStarted) {
                sessionId?.let { id -> runCatching { context.inspectInstallSession(id) }.getOrNull() }
            } else {
                null
            }
            return when (val resolution = classifyInstallReconciliation(commitStarted, installedIdentityMatches, serverState)) {
                InstallReconciliation.PreCommit -> {
                    val abandoned = abandonUncommitted()
                    if (abandoned) sessionHandle?.forget()
                    PrivilegedInstallResult.Failed(
                        canFallbackToSystemInstaller(commitStarted, terminalFailure = false, preCommitAbandoned = abandoned),
                        message,
                    )
                }
                InstallReconciliation.Installed -> {
                    sessionHandle?.settle(InstallSessionTerminal.Success)
                    terminalResult() ?: PrivilegedInstallResult.Installed
                }
                is InstallReconciliation.Pending -> {
                    // Session absence alone can race successful replacement. Only an explicit terminal
                    // failure callback enables fallback; unknown outcomes remain process-pending.
                    val detail = if (resolution.serverState == InstallSessionServerState.COMMITTING) {
                        "系统仍保留安装会话"
                    } else {
                        "无法确认最终安装结果"
                    }
                    PrivilegedInstallResult.Failed(false, message + "；" + detail + "。请等待系统完成后检查应用版本，再重试。")
                }
            }
        }

        try {
            val uid = context.serverInfo.uid
            val isRootOrShell = uid == 0 || uid == Process.SHELL_UID
            val marketPackage = systemAppMarketPackage()
            val installerPackage = if (isRootOrShell) "com.android.shell" else {
                requireNotNull(app.packageManager.getPackagesForUid(uid)?.firstOrNull()) { "无法确定安装器包名" }
            }
            val sessionInstallerPackage = if (!AndroidTarget.P && isRootOrShell) marketPackage ?: installerPackage else installerPackage
            val createdId = context.createInstallSession(
                packageName = verified.identity.packageName,
                apkSize = file.length(),
                apkSha256 = verified.sha256,
                installerPackage = installerPackage,
                sessionInstallerPackage = sessionInstallerPackage,
                marketPackage = marketPackage,
            )
            sessionId = createdId
            // Register before any APK bytes are sent so every subsequent failure owns a local handle.
            val handle = updateInstallSessions.register(createdId, file.absolutePath)
            sessionHandle = handle
            val callback = InstallSessionCallback(handle, completion)
            listOf(context.serverLifecycleBinder, context.installCallbackBinder).distinct().forEach { binder ->
                binder.linkToDeath(deathRecipient, 0)
                linkedBinders += binder
            }
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { apkFd ->
                context.writeInstallSession(createdId, apkFd)
            }
            ensureActive()
            val receiver = context.createInstallSessionResultSender(createdId, installerPackage, object : IInstallResultListener.Stub() {
                override fun onResult(result: Intent) {
                    when (val status = result.getIntExtra(PackageInstaller.EXTRA_STATUS, Int.MIN_VALUE)) {
                        PackageInstaller.STATUS_SUCCESS -> callback.accept(InstallEvent.Success)
                        PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                            val intent = IntentCompat.getParcelableExtra(result, Intent.EXTRA_INTENT, Intent::class.java)
                            if (intent != null) callback.accept(InstallEvent.Pending(intent))
                            else completion.disconnected()
                        }
                        PackageInstaller.STATUS_FAILURE,
                        PackageInstaller.STATUS_FAILURE_BLOCKED,
                        PackageInstaller.STATUS_FAILURE_ABORTED,
                        PackageInstaller.STATUS_FAILURE_INVALID,
                        PackageInstaller.STATUS_FAILURE_CONFLICT,
                        PackageInstaller.STATUS_FAILURE_STORAGE,
                        PackageInstaller.STATUS_FAILURE_INCOMPATIBLE,
                        PackageInstaller.STATUS_FAILURE_TIMEOUT -> callback.accept(InstallEvent.Failure(
                            result.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)?.takeIf { it.isNotBlank() }
                                ?: "特权安装失败，状态码：" + status,
                        ))
                        else -> completion.disconnected() // Missing/unrecognised status is not a failure.
                    }
                }
            })
            ensureActive()
            commitStarted = true
            context.commitInstallSession(createdId, receiver)
            when (val result = completion.await(INSTALL_RESULT_TIMEOUT_MILLIS) { intent ->
                withContext(Dispatchers.Main) { app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }) {
                InstallEvent.Success -> PrivilegedInstallResult.Installed
                is InstallEvent.Failure -> PrivilegedInstallResult.Failed(true, result.message)
                is InstallEvent.Pending -> error("Pending action did not reach a terminal result")
            }
        } catch (_: TimeoutCancellationException) {
            reconcile("等待安装回调超时")
        } catch (error: CancellationException) {
            reconcile("安装等待已取消")
            throw error
        } catch (error: Exception) {
            reconcile(error.message ?: "特权安装异常")
        } finally {
            completion.close()
            linkedBinders.forEach { binder -> runCatching { binder.unlinkToDeath(deathRecipient, 0) } }
        }
    }
}
