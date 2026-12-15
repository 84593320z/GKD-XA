package li.gkd.app.util

import li.gkd.app.text.UiStrings
import li.gkd.app.ui.component.GkActionButton
import li.gkd.app.util.ToastUtils.toast
import li.gkd.app.util.TimeUtils.throttle
import android.content.Intent
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import li.gkd.app.META
import li.gkd.app.MainActivity
import li.gkd.app.app
import li.gkd.app.data.backup.BackupManager
import li.gkd.app.platform.hasPrivilegedInstallCapability
import li.gkd.app.platform.installPackagePrivileged
import li.gkd.app.platform.updateInstallSessions
import li.gkd.app.platform.verifyUpdatePackage
import li.gkd.app.platform.PrivilegedInstallResult
import li.gkd.app.store.FileStateStore
import li.gkd.app.store.AppStore.storeFlow
import li.gkd.app.ui.share.logUiError
import li.gkd.app.ui.share.safeUiErrorMessage
import li.gkd.app.ui.component.GkAlertDialog
import li.songe.codeorigin.CallSite
import java.io.File
import java.net.URI
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.time.Duration.Companion.days
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.Text


private val UPDATE_URL: String
    get() = UpdateChannelOption.objects.findOption(storeFlow.value.updateChannel).url

@Serializable
data class GitHubReleaseAsset(
    val name: String,
    val size: Long,
    @SerialName("browser_download_url")
    val browserDownloadUrl: String,
    val digest: String? = null,
)

@Serializable
data class GitHubRelease(
    @SerialName("tag_name")
    val tagName: String,
    val name: String? = null,
    val body: String? = null,
    @SerialName("published_at")
    val publishedAt: String? = null,
    val assets: List<GitHubReleaseAsset> = emptyList(),
)

@Serializable
data class NewVersion(
    val versionCode: Int? = null,
    val versionName: String,
    val downloadUrl: String,
    val fileSize: Long,
    val versionLogs: List<VersionLog> = emptyList(),
    val releaseNotes: String? = null,
    val sha256: String? = null,
) {
    val absoluteDownloadUrl: String
        get() = downloadUrl.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            ?: URI(UPDATE_URL).resolve(downloadUrl).toString()
}

@Serializable
data class VersionLog(
    val name: String,
    val code: Int,
    val desc: String,
)

private fun String.parseGitHubTime(): Long? {
    if (!Regex("""[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z""").matches(this)) return null
    return runCatching {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            isLenient = false
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val position = ParsePosition(0)
        format.parse(this, position)?.takeIf { position.index == length }?.time
    }.getOrNull()
}

private fun compareNumericIdentifiers(left: String, right: String): Int =
    left.length.compareTo(right.length).takeIf { it != 0 } ?: left.compareTo(right)

internal fun compareSemanticVersionTags(candidate: String, current: String): Int? {
    data class Parsed(val core: List<String>, val prerelease: List<String>?)
    fun isNumericIdentifier(value: String): Boolean =
        value.isNotEmpty() && value.all { it in '0'..'9' }

    fun parse(value: String): Parsed? {
        val match = Regex("""^v?(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(?:-([0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*))?(?:\+([0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*))?$""").matchEntire(value) ?: return null
        val core = match.groupValues.drop(1).take(3)
        val prerelease = match.groupValues[4].takeIf(String::isNotEmpty)?.split(".")
        if (prerelease?.any { isNumericIdentifier(it) && it.length > 1 && it[0] == '0' } == true) return null
        // The optional +metadata group is syntax-checked above and omitted from precedence.
        return Parsed(core, prerelease)
    }
    val newer = parse(candidate) ?: return null
    val older = parse(current) ?: return null
    for ((a, b) in newer.core.zip(older.core)) {
        val comparison = compareNumericIdentifiers(a, b)
        if (comparison != 0) return comparison
    }
    if (newer.prerelease == null) return if (older.prerelease == null) 0 else 1
    if (older.prerelease == null) return -1
    for ((a, b) in newer.prerelease.zip(older.prerelease)) {
        if (a == b) continue
        val aNumeric = isNumericIdentifier(a)
        val bNumeric = isNumericIdentifier(b)
        return when {
            aNumeric && bNumeric -> compareNumericIdentifiers(a, b)
            aNumeric -> -1
            bNumeric -> 1
            else -> a.compareTo(b)
        }
    }
    return newer.prerelease.size.compareTo(older.prerelease.size)
}

internal fun isNewerGitHubRelease(
    candidateTag: String,
    currentVersionName: String,
    publishedAt: String?,
    currentCommitTime: Long,
): Boolean {
    return compareSemanticVersionTags(candidateTag, currentVersionName)?.let { it > 0 }
        ?: ((publishedAt?.parseGitHubTime() ?: 0L) > currentCommitTime)
}

private fun GitHubRelease.isNewerThanCurrent(): Boolean {
    if (tagName == META.tagName) return false
    return isNewerGitHubRelease(tagName, META.versionName, publishedAt, META.commitTime)
}

internal fun GitHubRelease.toNewVersion(): NewVersion {
    val expectedAssetName = "GKD-XA-$tagName.apk"
    val apkAsset = assets.singleOrNull { asset -> asset.name == expectedAssetName }
        ?: error("GitHub release must contain exactly one $expectedAssetName asset")
    return NewVersion(
        // GitHub tags do not encode Android versionCode. Read that from the verified APK.
        versionCode = null,
        versionName = tagName.removePrefix("v"),
        downloadUrl = apkAsset.browserDownloadUrl,
        fileSize = apkAsset.size,
        releaseNotes = body,
        sha256 = apkAsset.digest?.takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:"),
    )
}

private var lastCheckTime = 0L

class UpdateStatus(val scope: CoroutineScope) {
    private val checkUpdatingMutex = MutexState()
    val checkUpdatingFlow
        get() = checkUpdatingMutex.state
    private val newVersionFlow = MutableStateFlow<NewVersion?>(null)
    private val downloadStatusFlow = MutableStateFlow<LoadStatus<File>?>(null)
    private var downloadJob: Job? = null
    private var installJob: Job? = null
    private val ignoredReleaseNames by lazy {
        FileStateStore.createJsonFlow("ignore_release_names", default = { emptySet<String>() }, scope = scope)
    }

    private val ignoreVersionListFlow by lazy {
        FileStateStore.createJsonFlow(
            key = "ignore_version_list",
            default = { emptySet<Int>() },
            scope = scope,
        )
    }
    private var lastManual = false

    val canRecheck get() = System.currentTimeMillis() - lastCheckTime > 1.days.inWholeMilliseconds

    fun checkUpdate(
        manual: Boolean = false,
        @CallSite loc: String = "",
    ) {
        scope.launchLogged(Dispatchers.IO, loc = loc) {
            try {
                lastManual = manual
                checkUpdatingMutex.tryWithStateLock {
                    lastCheckTime = System.currentTimeMillis()
                    // Connectivity is determined by the bounded update request.
                    // 通道既可能是 GitHub Releases API（返回 release 对象），也可能是 version/*.json
                    // （直接就是 NewVersion）。按 URL 形态分流，而不是认某个具体仓库名 ——
                    // 之前这里写死了上游 fork 的仓库地址，换源后这条分支就永远进不去。
                    val updateUrl = UPDATE_URL
                    val metadata = client.downloadTextBounded(updateUrl, maxBytes = 1024 * 1024, timeoutMillis = 30_000L)
                    val newVersion = if (updateUrl.contains("api.github.com/repos/")) {
                        val release = json.decodeFromString<GitHubRelease>(metadata)
                        if (!release.isNewerThanCurrent()) {
                            if (manual) toast(UiStrings.updates_none, loc = loc)
                            return@tryWithStateLock
                        }
                        release.toNewVersion()
                    } else {
                        json.decodeFromString<NewVersion>(metadata).also { version ->
                            if (requireNotNull(version.versionCode) { "更新源缺少 versionCode" } <= META.versionCode) {
                                if (manual) toast(UiStrings.updates_none, loc = loc)
                                return@tryWithStateLock
                            }
                        }
                    }
                    if (
                        !manual &&
                        (newVersion.versionCode?.let { it in ignoreVersionListFlow.value }
                            ?: (newVersion.versionName in ignoredReleaseNames.value))
                    ) return@tryWithStateLock
                    newVersionFlow.value = newVersion
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logUiError("check update", e, loc = loc)
                if (manual) {
                    toast(safeUiErrorMessage(e), loc = "")
                }
            }
        }
    }

    private var downloadedVersion: NewVersion? = null

    private fun startDownload(newVersion: NewVersion) {
        if (downloadJob?.isActive == true || installJob?.isActive == true) return
        if (updateInstallSessions.hasPendingInstallations) {
            toast(UiStrings.update_install_pending)
            return
        }
        downloadedVersion = newVersion
        downloadStatusFlow.value = LoadStatus.Loading(0f)
        downloadJob = scope.launch(Dispatchers.IO) {
            var apkFile: File? = null
            try {
                apkFile = downloadUpdateApk(client, newVersion.absoluteDownloadUrl, FolderUtils.sharedDir, newVersion.fileSize, expectedSha256 = newVersion.sha256) { progress ->
                    downloadStatusFlow.update { if (it is LoadStatus.Loading) LoadStatus.Loading(progress) else it }
                }
                verifyUpdatePackage(apkFile, newVersion.versionCode, newVersion.versionName)
                ensureActive()
                val current = downloadStatusFlow.value
                if (current is LoadStatus.Loading && downloadStatusFlow.compareAndSet(current, LoadStatus.Success(apkFile))) {
                    apkFile = null // The success dialog now owns this file.
                }
            } catch (error: Exception) {
                // Treat only the download's own deadline as failure. Parent cancellation stays silent.
                ensureActive()
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                logUiError("download or verify update", error)
                downloadStatusFlow.update { if (it is LoadStatus.Loading) LoadStatus.Failure(error) else it }
            } finally {
                apkFile?.delete()
                downloadJob = null
            }
        }
    }

    @Composable
    fun UpgradeDialog() {
        newVersionFlow.collectAsStateWithLifecycle().value?.let { newVersionVal ->
            val context = LocalContext.current
            val backupScope = rememberCoroutineScope()
            val text = remember {
                val logs = newVersionVal.versionLogs.takeWhile { v ->
                    v.code > META.versionCode
                }
                "v${META.versionName} -> v${newVersionVal.versionName}\n\n${
                    if (logs.size > 1) {
                        logs.joinToString("\n\n") { v -> "v${v.name}\n${v.desc}" }
                    } else if (logs.isNotEmpty()) {
                        logs.first().desc
                    } else {
                        newVersionVal.releaseNotes.orEmpty()
                    }
                }".trimEnd()
            }
            GkAlertDialog(
                title = {
                    Text(text = UiStrings.update_new_version)
                },
                text = {
                    Text(
                        text = text,
                        modifier = Modifier.fillMaxWidth(),
                    )
                },
                onDismissRequest = { newVersionFlow.value = null },
                confirmButton = {
                    GkActionButton(emphasized = true, onClick = {
                        newVersionFlow.value = null
                        startDownload(newVersionVal)
                    }) {
                        Text(text = UiStrings.update_download)
                    }
                },
                dismissButton = {
                    // 升级前先备份（对齐上游 98139c4b）：导出后拉起分享，弹窗保留，用户备份完再点下载
                    GkActionButton(onClick = throttle {
                        backupScope.launch {
                            try {
                                val activity = context as? MainActivity ?: return@launch
                                if (!activity.mainVm.dialogRequests.confirm(
                                        title = UiStrings.backup_share_full_confirm,
                                        text = UiStrings.backup_full_credentials_warning,
                                        confirmText = UiStrings.backup_share_continue,
                                    )
                                ) return@launch
                                val file = BackupManager.exportData { count ->
                                    activity.mainVm.dialogRequests.showMessage(
                                        UiStrings.backup_export,
                                        UiStrings.backup_export_missing_bodies(count),
                                    )
                                }
                                MainActivity.awaitCurrentResumed().shareFile(file, UiStrings.backup_share)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                logUiError("export backup before update", e)
                                toast(UiStrings.update_export_error(safeUiErrorMessage(e)))
                            }
                        }
                    }) {
                        Text(text = UiStrings.update_backup_first)
                    }
                    GkActionButton(onClick = { newVersionFlow.value = null }) {
                        Text(text = UiStrings.action_cancel)
                    }
                    if (!lastManual) {
                        GkActionButton(onClick = {
                            newVersionFlow.value = null
                            val code = newVersionVal.versionCode
                            if (code != null) ignoreVersionListFlow.update { it + code }
                            else ignoredReleaseNames.update { it + newVersionVal.versionName }
                            toast(UiStrings.update_version_ignored)
                        }) {
                            Text(text = UiStrings.action_ignore)
                        }
                    }
                },
            )
        }

        downloadStatusFlow.collectAsStateWithLifecycle().value?.let { downloadStatusVal ->
            when (downloadStatusVal) {
                is LoadStatus.Loading -> {
                    GkAlertDialog(
                        properties = androidx.compose.ui.window.DialogProperties(
                            dismissOnBackPress = false,
                            dismissOnClickOutside = false,
                        ),
                        title = { Text(text = UiStrings.image_downloading) },
                        text = {
                            LinearProgressIndicator(
                                progress = downloadStatusVal.progress,
                            )
                        },
                        onDismissRequest = {},
                        confirmButton = {
                            GkActionButton(onClick = {
                                downloadJob?.cancel()
                                downloadStatusFlow.update { if (it is LoadStatus.Loading) null else it }
                            }) {
                                Text(text = UiStrings.download_abort)
                            }
                        },
                    )
                }

                is LoadStatus.Failure -> {
                    GkAlertDialog(
                        title = { Text(text = UiStrings.download_failed) },
                        text = {
                            Text(text = safeUiErrorMessage(downloadStatusVal.exception))
                        },
                        onDismissRequest = { downloadStatusFlow.value = null },
                        confirmButton = {
                            GkActionButton(onClick = {
                                downloadStatusFlow.value = null
                            }) {
                                Text(text = UiStrings.action_close)
                            }
                        },
                    )
                }

                is LoadStatus.Success -> {
                    GkAlertDialog(
                        title = { Text(text = UiStrings.download_complete) },
                        text = {
                            Text(text = UiStrings.update_ready_to_install)
                        },
                        onDismissRequest = { downloadStatusFlow.value = null },
                        dismissButton = {
                            GkActionButton(onClick = {
                                downloadStatusFlow.value = null
                            }) {
                                Text(text = UiStrings.action_close)
                            }
                        },
                        confirmButton = {
                            GkActionButton(onClick = throttle {
                                installDownloadedApk(downloadStatusVal.result)
                            }) {
                                Text(text = UiStrings.action_install)
                            }
                        })
                }
            }
        }
    }
    /** Every route is validated and backed up before handing the APK to an installer. */
    private fun installDownloadedApk(file: File) {
        if (installJob?.isActive == true) return
        if (updateInstallSessions.hasPendingInstallations) {
            toast(UiStrings.update_install_pending)
            return
        }
        val version = downloadedVersion ?: return
        installJob = scope.launch(Dispatchers.IO) {
            try {
                val verified = verifyUpdatePackage(file, version.versionCode, version.versionName)
                try {
                    BackupManager.createPreUpgradeBackup { count ->
                        toast(UiStrings.backup_export_missing_bodies(count), forced = true)
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    logUiError("pre-upgrade backup", error)
                    toast(UiStrings.update_backup_failed(safeUiErrorMessage(error)))
                    return@launch
                }
                // Backup may suspend while another UpdateStatus starts an installation.
                if (updateInstallSessions.hasPendingInstallations) {
                    toast(UiStrings.update_install_pending)
                    return@launch
                }
                if (!hasPrivilegedInstallCapability()) {
                    verifyUpdatePackage(file, version.versionCode, version.versionName)
                    withContext(Dispatchers.Main) { installApk(file) }
                    downloadStatusFlow.value = null
                    return@launch
                }
                when (val result = installPackagePrivileged(file, verified)) {
                    PrivilegedInstallResult.Installed -> downloadStatusFlow.value = null
                    is PrivilegedInstallResult.Failed -> {
                        if (result.canUseSystemInstaller && !updateInstallSessions.hasPendingInstallations) {
                            verifyUpdatePackage(file, version.versionCode, version.versionName)
                            toast(UiStrings.update_install_fallback)
                            withContext(Dispatchers.Main) { installApk(file) }
                            downloadStatusFlow.value = null
                        } else {
                            LogUtils.d("privileged install result unresolved", result.message)
                            toast(UiStrings.update_install_pending)
                        }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logUiError("update installation stopped", error)
                toast(UiStrings.update_install_stopped(safeUiErrorMessage(error)))
            } finally {
                installJob = null
            }
        }
    }

}


private fun installApk(file: File) {
    val uri = FileProvider.getUriForFile(
        app,
        "${app.packageName}.provider",
        file
    )
    val intent = Intent(Intent.ACTION_VIEW).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        setDataAndType(uri, "application/vnd.android.package-archive")
    }
    app.tryStartActivity(intent)
}
