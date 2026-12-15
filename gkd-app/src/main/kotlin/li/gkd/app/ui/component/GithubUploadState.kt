package li.gkd.app.ui.component

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import li.gkd.app.data.GithubPoliciesAsset
import li.gkd.app.store.FileStateStore
import li.gkd.app.store.GithubUploadRecoveryRecord
import li.gkd.app.store.GithubUploadRecoveryStore
import li.gkd.app.text.UiStrings
import li.gkd.app.ui.share.logUiError
import li.gkd.app.ui.share.safeUiErrorMessage
import li.gkd.app.util.Github.uploadFileToGithub
import li.gkd.app.util.GithubCookieException
import li.gkd.app.util.attachGithubUploadConfirmedAsset
import li.gkd.app.util.githubUploadConfirmedAssetOrNull
import li.gkd.app.util.TimeUtils.throttle
import li.gkd.app.util.ToastUtils.toast
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal class SnapshotUploadRecovery(
    val findMatch: (List<GithubUploadRecoveryRecord>) -> GithubUploadRecoveryRecord?,
    val confirmedRecord: (String) -> GithubUploadRecoveryRecord,
    val reconcile: suspend (GithubUploadRecoveryRecord) -> Boolean,
)

class GithubUploadItem internal constructor(
    val label: String,
    val getFile: suspend () -> File,
    val releaseFile: suspend (File) -> Unit,
    val onSuccessResult: suspend (GithubPoliciesAsset) -> Boolean = { true },
    val reconcileConfirmedAsset: (suspend (GithubPoliciesAsset) -> Boolean)? = null,
    val reconcileConfirmedLink: (suspend (String, Int?) -> Boolean)? = null,
    val previousAssetId: Int? = null,
    val persistenceKey: String? = null,
    val showHref: (GithubPoliciesAsset) -> String = { it.shortHref },
    val persistenceKeyProvider: (() -> String?)? = null,
    internal val snapshotRecovery: SnapshotUploadRecovery? = null,
) {
    internal fun currentPersistenceKey(): String? = persistenceKeyProvider?.invoke() ?: persistenceKey

    internal fun confirmedRecord(asset: GithubPoliciesAsset): GithubUploadRecoveryRecord? {
        val key = currentPersistenceKey() ?: return null
        val link = showHref(asset)
        return snapshotRecovery?.confirmedRecord?.invoke(link)
            ?: GithubUploadRecoveryRecord(key, link, previousAssetId)
    }
}

private class GithubUploadJournalWriteFailure(cause: Exception) : IOException(cause)
private class GithubUploadJournalCleanupFailure(cause: Exception) : IOException(cause)

internal data class GithubUploadCancellationOutcome(
    val confirmedLink: String?,
    val skippedCount: Int,
)

internal fun githubUploadCancellationOutcome(
    item: GithubUploadItem,
    cancelled: CancellationException,
    itemIndex: Int,
    totalItems: Int,
): GithubUploadCancellationOutcome {
    val confirmedAsset = cancelled.githubUploadConfirmedAssetOrNull()
    return GithubUploadCancellationOutcome(
        confirmedLink = confirmedAsset?.let(item.showHref),
        skippedCount = totalItems - itemIndex - if (confirmedAsset == null) 0 else 1,
    )
}

private suspend fun persistGithubUploadSuccess(
    item: GithubUploadItem,
    asset: GithubPoliciesAsset,
    cancellation: CancellationException? = null,
    onConfirmedAsset: suspend (GithubPoliciesAsset) -> Unit = {},
    onPersistenceFailure: suspend (GithubPoliciesAsset, Exception) -> Unit = { _, _ -> },
    onPersistenceSuccess: suspend (GithubPoliciesAsset) -> Unit = {},
) {
    var confirmedJournalFailure: Exception? = null
    try {
        withContext(NonCancellable) { onConfirmedAsset(asset) }
    } catch (failure: Exception) {
        confirmedJournalFailure = failure
    }

    try {
        withContext(NonCancellable) {
            if (!item.onSuccessResult(asset)) throw IOException("Confirmed GitHub asset was not saved locally")
        }
        withContext(NonCancellable) { onPersistenceSuccess(asset) }
    } catch (callbackCancellation: CancellationException) {
        confirmedJournalFailure?.let { if (it !== callbackCancellation) callbackCancellation.addSuppressed(it) }
        try { withContext(NonCancellable) { onPersistenceFailure(asset, callbackCancellation) } } catch (reportFailure: Exception) {
            if (reportFailure !== callbackCancellation) callbackCancellation.addSuppressed(reportFailure)
        }
        if (cancellation != null) {
            if (callbackCancellation !== cancellation) cancellation.addSuppressed(callbackCancellation)
        } else {
            callbackCancellation.attachGithubUploadConfirmedAsset(asset)
            throw callbackCancellation
        }
    } catch (callbackFailure: Exception) {
        confirmedJournalFailure?.let { if (it !== callbackFailure) callbackFailure.addSuppressed(it) }
        try { withContext(NonCancellable) { onPersistenceFailure(asset, callbackFailure) } } catch (reportFailure: Exception) {
            if (reportFailure !== callbackFailure) callbackFailure.addSuppressed(reportFailure)
        }
        if (cancellation != null) {
            if (callbackFailure !== cancellation) cancellation.addSuppressed(callbackFailure)
        } else {
            // Logging is best-effort: a confirmed remote asset must not become retryable if diagnostics fail.
            try {
                logUiError("Persist confirmed GitHub upload", callbackFailure)
            } catch (loggingFailure: Exception) {
                callbackFailure.addSuppressed(loggingFailure)
            }
        }
    }

    if (cancellation == null) {
        try {
            currentCoroutineContext().ensureActive()
        } catch (cancelled: CancellationException) {
            cancelled.attachGithubUploadConfirmedAsset(asset)
            throw cancelled
        }
    }
}

internal suspend fun uploadGithubItem(
    item: GithubUploadItem,
    cookie: String,
    onProgress: (Float) -> Unit,
    onConfirmedAsset: suspend (GithubPoliciesAsset) -> Unit = {},
    onPersistenceFailure: suspend (GithubPoliciesAsset, Exception) -> Unit = { _, _ -> },
    onPersistenceSuccess: suspend (GithubPoliciesAsset) -> Unit = {},
    uploader: suspend (String, File, (Float) -> Unit, suspend (GithubPoliciesAsset) -> Unit) -> GithubPoliciesAsset,
): String {
    val file = item.getFile()
    try {
        var confirmedJournalFailure: Exception? = null
        var journaled = false
        val asset = try {
            uploader(cookie, file, onProgress) { confirmedAsset ->
                try {
                    withContext(NonCancellable) {
                        onConfirmedAsset(confirmedAsset)
                        journaled = true
                    }
                } catch (cancelled: CancellationException) {
                    cancelled.attachGithubUploadConfirmedAsset(confirmedAsset)
                    throw cancelled
                } catch (failure: Exception) {
                    confirmedJournalFailure = failure
                }
            }
        } catch (cancelled: CancellationException) {
            val confirmedAsset = cancelled.githubUploadConfirmedAssetOrNull()
                ?: throw cancelled
            persistGithubUploadSuccess(
                item, confirmedAsset, cancelled,
                onConfirmedAsset = { if (!journaled) onConfirmedAsset(it) },
                onPersistenceFailure = onPersistenceFailure,
                onPersistenceSuccess = onPersistenceSuccess,
            )
            throw cancelled
        }
        persistGithubUploadSuccess(
            item, asset,
            onConfirmedAsset = { confirmedJournalFailure?.let { throw it } },
            onPersistenceFailure = onPersistenceFailure,
            onPersistenceSuccess = onPersistenceSuccess,
        )
        return item.showHref(asset)
    } finally {
        withContext(NonCancellable) {
            try {
                item.releaseFile(file)
            } catch (failure: Exception) {
                runCatching { logUiError("Release GitHub upload archive", failure) }
            }
        }
    }
}

internal data class GithubUploadPersistenceFailure(
    val persistenceKey: String?,
    val label: String,
    val link: String,
    val message: String,
    val reconcile: (suspend () -> Boolean)? = null,
    val needsCallbackBinding: Boolean = false,
    val previousAssetId: Int? = null,
    val record: GithubUploadRecoveryRecord? = null,
)

private class GithubUploadRequest(
    var pendingItems: List<GithubUploadItem>,
    val batch: Boolean,
    val onFinished: (() -> Unit)?,
) {
    val links = mutableListOf<String>()
    val failures = mutableListOf<Pair<String, String>>()
    val persistenceFailures = mutableListOf<GithubUploadPersistenceFailure>()
}

internal sealed interface GithubUploadStatus {
    data class Loading(
        val batch: Boolean,
        val index: Int,
        val total: Int,
        val label: String,
        val progress: Float,
    ) : GithubUploadStatus

    data class Finished(
        val batch: Boolean,
        val links: List<String>,
        val failures: List<Pair<String, String>>,
        val remainingCount: Int,
        val cancelled: Boolean,
        val cookieExpired: Boolean,
        val persistenceFailures: List<GithubUploadPersistenceFailure> = emptyList(),
        val reconciliationInProgress: Boolean = false,
    ) : GithubUploadStatus
}

class GithubUploadState internal constructor(
    private val scope: CoroutineScope,
    private val onOpenCookieHelp: () -> Unit,
    private val cookieFlowOverride: MutableStateFlow<String>? = null,
    private val fileUploader: suspend (String, File, (Float) -> Unit, suspend (GithubPoliciesAsset) -> Unit) -> GithubPoliciesAsset =
        { cookie, file, onProgress, onConfirmedAsset ->
            uploadFileToGithub(cookie, file, onProgress, onConfirmedAsset = onConfirmedAsset)
        },
    private val recoveryStore: GithubUploadRecoveryStore = GithubUploadRecoveryStore(),
) {
    private val cookieFlow by lazy {
        cookieFlowOverride ?: FileStateStore.createTextFlow(
            key = "github_cookie",
            decode = { it ?: "" },
            encode = { it },
            private = true,
            scope = scope,
        )
    }
    private val cookieEditorVisibleFlow = MutableStateFlow(false)
    private val cookieDraftFlow = MutableStateFlow("")
    internal val statusFlow = MutableStateFlow<GithubUploadStatus?>(null)
    private var activeRequest: GithubUploadRequest? = null
    private var uploadJob: Job? = null
    private val unresolvedPersistenceFailures = mutableMapOf<String, GithubUploadPersistenceFailure>()
    private var recoveryStoreLoadFailure: Exception? = null

    private fun unresolvedPersistenceFailure(item: GithubUploadItem): GithubUploadPersistenceFailure? {
        val queuedKey = item.currentPersistenceKey() ?: return null
        fun unavailable() = GithubUploadPersistenceFailure(
            persistenceKey = queuedKey, label = item.label, link = "",
            message = UiStrings.upload_recovery_unreadable,
        )
        if (recoveryStoreLoadFailure != null) return unavailable()
        val recovery = item.snapshotRecovery
        val matched = if (recovery == null) null else {
            val records = synchronized(unresolvedPersistenceFailures) {
                unresolvedPersistenceFailures.values.mapNotNull { it.record }
            }
            if (records.isEmpty()) return null
            try {
                recovery.findMatch(records) ?: return null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return unavailable()
            }
        }
        val key = matched?.persistenceKey ?: queuedKey
        val existing = synchronized(unresolvedPersistenceFailures) { unresolvedPersistenceFailures[key] } ?: return null
        if (!existing.needsCallbackBinding) return existing
        val callback: (suspend () -> Boolean)? = if (recovery != null && matched != null) {
            suspend { recovery.reconcile(matched) }
        } else item.reconcileConfirmedLink?.let { reconcile ->
            suspend { reconcile(existing.link, existing.previousAssetId) }
        }
        val bound = existing.copy(
            label = item.label,
            reconcile = callback,
            needsCallbackBinding = callback == null,
        )
        synchronized(unresolvedPersistenceFailures) {
            if (unresolvedPersistenceFailures[key]?.link == existing.link) unresolvedPersistenceFailures[key] = bound
        }
        return bound
    }

    private fun rememberPersistenceFailure(failure: GithubUploadPersistenceFailure) {
        failure.persistenceKey?.let { key ->
            synchronized(unresolvedPersistenceFailures) { unresolvedPersistenceFailures[key] = failure }
        }
    }

    private fun forgetPersistenceFailure(failure: GithubUploadPersistenceFailure) {
        failure.persistenceKey?.let { key ->
            synchronized(unresolvedPersistenceFailures) {
                if (unresolvedPersistenceFailures[key]?.link == failure.link) unresolvedPersistenceFailures.remove(key)
            }
        }
    }

    init {
        try {
            recoveryStore.load().forEach { record ->
                unresolvedPersistenceFailures[record.persistenceKey] = GithubUploadPersistenceFailure(
                    persistenceKey = record.persistenceKey,
                    label = "",
                    link = record.link,
                    message = UiStrings.upload_recovery_pending,
                    needsCallbackBinding = true,
                    previousAssetId = record.previousAssetId,
                    record = record,
                )
            }
        } catch (failure: Exception) {
            recoveryStoreLoadFailure = failure
        }
        scope.launch(Dispatchers.IO) { cookieFlow.value }
    }

    fun startTask(item: GithubUploadItem): Boolean = start(listOf(item), batch = false)

    fun startBatchTask(
        items: List<GithubUploadItem>,
        onFinished: (() -> Unit)? = null,
    ): Boolean = start(items, batch = true, onFinished = onFinished)

    private fun start(
        items: List<GithubUploadItem>,
        batch: Boolean,
        onFinished: (() -> Unit)? = null,
    ): Boolean {
        if (items.isEmpty() || activeRequest != null || uploadJob != null ||
            statusFlow.value != null || cookieEditorVisibleFlow.value
        ) return false
        val request = GithubUploadRequest(items, batch, onFinished)
        activeRequest = request
        // Only pending screenshot records require file hashing. Keep that work off the UI thread.
        if (items.any { it.snapshotRecovery != null } &&
            synchronized(unresolvedPersistenceFailures) { unresolvedPersistenceFailures.isNotEmpty() }
        ) {
            scope.launch {
                val checked = withContext(Dispatchers.IO) { items.map { it to unresolvedPersistenceFailure(it) } }
                if (activeRequest === request) prepareRequest(request, checked)
            }
        } else {
            prepareRequest(request, items.map { it to unresolvedPersistenceFailure(it) })
        }
        return true
    }

    private fun prepareRequest(
        request: GithubUploadRequest,
        checked: List<Pair<GithubUploadItem, GithubUploadPersistenceFailure?>>,
    ) {
        val blocked = checked.mapNotNull { it.second }.distinctBy { it.persistenceKey }
        val uploadable = checked.filter { it.second == null }.map { it.first }
        request.pendingItems = uploadable
        request.links.addAll(blocked.map { it.link }.filter { it.isNotEmpty() })
        request.persistenceFailures.addAll(blocked)
        if (uploadable.isEmpty()) {
            statusFlow.value = GithubUploadStatus.Finished(
                batch = request.batch,
                links = request.links.toList(),
                failures = emptyList(),
                remainingCount = 0,
                cancelled = false,
                cookieExpired = false,
                persistenceFailures = request.persistenceFailures.toList(),
            )
            return
        }
        val cookie = cookieFlow.value
        if (cookie.isEmpty()) {
            toast(UiStrings.upload_cookie_required)
            showCookieEditor()
        } else {
            executeRequest(request, cookie)
        }
    }

    fun editCookie() {
        if (uploadJob == null && activeRequest == null) showCookieEditor()
    }

    fun openCookieHelp() {
        hideCookieEditor()
        activeRequest = null
        closeUploadStatus()
        onOpenCookieHelp()
    }

    private fun executeRequest(request: GithubUploadRequest, cookie: String) {
        statusFlow.value = GithubUploadStatus.Loading(
            batch = request.batch,
            index = 1,
            total = request.pendingItems.size,
            label = request.pendingItems.first().label,
            progress = 0f,
        )
        uploadJob = scope.launch(Dispatchers.IO) {
            val items = request.pendingItems
            var pendingFromCookie = emptyList<GithubUploadItem>()
            var cookieFailure: Pair<String, String>? = null
            var skippedCount = 0
            var cancelled = false
            var cancellationToRethrow: CancellationException? = null
            for ((index, item) in items.withIndex()) {
                statusFlow.value = GithubUploadStatus.Loading(
                    batch = request.batch,
                    index = index + 1,
                    total = items.size,
                    label = item.label,
                    progress = 0f,
                )
                try {
                    val link = uploadItem(
                        item = item, cookie = cookie,
                        onProgress = { progress ->
                            statusFlow.value = GithubUploadStatus.Loading(
                                batch = request.batch, index = index + 1, total = items.size,
                                label = item.label, progress = progress,
                            )
                        },
                        onConfirmedAsset = { asset ->
                            item.confirmedRecord(asset)?.let { record ->
                                try {
                                    recoveryStore.put(record)
                                } catch (failure: CancellationException) {
                                    throw failure
                                } catch (failure: Exception) {
                                    throw GithubUploadJournalWriteFailure(failure)
                                }
                            }
                        },
                        onPersistenceFailure = { asset, failure -> recordPersistenceFailure(request, item, asset, failure) },
                        onPersistenceSuccess = { asset ->
                            item.currentPersistenceKey()?.let { key ->
                                try {
                                    recoveryStore.remove(key, item.showHref(asset))
                                } catch (failure: CancellationException) {
                                    throw failure
                                } catch (failure: Exception) {
                                    throw GithubUploadJournalCleanupFailure(failure)
                                }
                            }
                        },
                    )
                    request.links.add(link)
                } catch (e: CancellationException) {
                    cancelled = true
                    cancellationToRethrow = e
                    val outcome = githubUploadCancellationOutcome(item, e, index, items.size)
                    outcome.confirmedLink?.let(request.links::add)
                    skippedCount = outcome.skippedCount
                    break
                } catch (e: GithubCookieException) {
                    runCatching { logUiError("GitHub upload cookie", e) }
                    cookieFailure = item.label to UiStrings.github_cookie_expired
                    pendingFromCookie = items.drop(index)
                    break
                } catch (e: Exception) {
                    runCatching { logUiError("GitHub upload", e) }
                    request.failures.add(item.label to safeUiErrorMessage(e))
                }
            }
            request.pendingItems = pendingFromCookie
            uploadJob = null
            val remainingCount = request.failures.size + pendingFromCookie.size + skippedCount
            if (request.batch && remainingCount == 0 && request.persistenceFailures.isEmpty() && !cancelled) {
                activeRequest = null
                statusFlow.value = null
                request.onFinished?.invoke()
            } else if (!request.batch && cancelled && request.links.isEmpty()) {
                // Keep pre-confirmation cancellation silent; confirmed links stay visible below.
                activeRequest = null
                statusFlow.value = null
            } else {
                statusFlow.value = GithubUploadStatus.Finished(
                    batch = request.batch,
                    links = request.links.toList(),
                    failures = request.failures + listOfNotNull(cookieFailure),
                    remainingCount = remainingCount,
                    cancelled = cancelled,
                    cookieExpired = pendingFromCookie.isNotEmpty(),
                    persistenceFailures = request.persistenceFailures.toList(),
                )
            }
            cancellationToRethrow?.let { throw it }
        }
    }

    private fun recordPersistenceFailure(
        request: GithubUploadRequest,
        item: GithubUploadItem,
        asset: GithubPoliciesAsset,
        failure: Exception,
    ) {
        val record = item.confirmedRecord(asset)
        val issue = GithubUploadPersistenceFailure(
            persistenceKey = record?.persistenceKey,
            record = record,
            label = item.label,
            link = item.showHref(asset),
            message = when {
                failure is GithubUploadJournalCleanupFailure -> UiStrings.upload_recovery_cleanup_failed
                failure.suppressed.any { it is GithubUploadJournalWriteFailure } -> UiStrings.upload_recovery_write_failed
                else -> UiStrings.upload_recovery_save_failed
            },
            reconcile = if (record != null && item.snapshotRecovery != null) {
                suspend { item.snapshotRecovery.reconcile(record) }
            } else item.reconcileConfirmedAsset?.let { callback -> { callback(asset) } }
                ?: item.reconcileConfirmedLink?.let { callback -> { callback(item.showHref(asset), item.previousAssetId) } },
        )
        request.persistenceFailures.add(issue)
        rememberPersistenceFailure(issue)
    }

    private suspend fun uploadItem(
        item: GithubUploadItem,
        cookie: String,
        onProgress: (Float) -> Unit,
        onConfirmedAsset: suspend (GithubPoliciesAsset) -> Unit,
        onPersistenceFailure: suspend (GithubPoliciesAsset, Exception) -> Unit,
        onPersistenceSuccess: suspend (GithubPoliciesAsset) -> Unit,
    ): String = uploadGithubItem(
        item = item, cookie = cookie, onProgress = onProgress,
        onConfirmedAsset = onConfirmedAsset,
        onPersistenceFailure = onPersistenceFailure,
        onPersistenceSuccess = onPersistenceSuccess,
        uploader = { uploadCookie, file, listener, onConfirmedAsset ->
            fileUploader(uploadCookie, file, listener, onConfirmedAsset)
        },
    )

    private fun showCookieEditor() {
        cookieDraftFlow.value = cookieFlow.value
        cookieEditorVisibleFlow.value = true
    }

    private fun hideCookieEditor() {
        cookieEditorVisibleFlow.value = false
        cookieDraftFlow.value = ""
    }

    private fun updateCookieDraft(value: String) {
        cookieDraftFlow.value = value.filter { it != '\n' && it != '\r' }
    }

    private fun saveCookie() {
        val cookie = cookieDraftFlow.value.trim()
        cookieFlow.value = cookie
        hideCookieEditor()
        toast(UiStrings.update_success)
        activeRequest?.takeIf { it.pendingItems.isNotEmpty() }
            ?.let { executeRequest(it, cookie) }
    }

    private fun dismissCookieEditor() {
        hideCookieEditor()
        if (statusFlow.value == null && uploadJob == null) activeRequest = null
    }

    private fun stopTask() {
        if (statusFlow.value is GithubUploadStatus.Loading) {
            uploadJob?.cancel(UiStrings.upload_cancelled)
        }
    }

    internal fun reconcilePersistenceFailure(failure: GithubUploadPersistenceFailure) {
        val current = statusFlow.value as? GithubUploadStatus.Finished ?: return
        if (current.reconciliationInProgress) return
        val index = current.persistenceFailures.indexOfFirst {
            it.persistenceKey == failure.persistenceKey && it.link == failure.link
        }
        if (index < 0) return
        val issue = current.persistenceFailures[index]
        val reconcile = issue.reconcile ?: return
        statusFlow.value = current.copy(reconciliationInProgress = true)
        scope.launch(Dispatchers.IO) {
            var saved: Boolean? = null
            var reconciliationFailure: Exception? = null
            try {
                saved = reconcile()
                if (saved == true) issue.persistenceKey?.let { recoveryStore.remove(it, issue.link) }
            } catch (cancelled: CancellationException) {
                (statusFlow.value as? GithubUploadStatus.Finished)?.let {
                    statusFlow.value = it.copy(reconciliationInProgress = false)
                }
                throw cancelled
            } catch (failure: Exception) {
                if (saved != true) saved = false
                reconciliationFailure = failure
            }
            val latest = statusFlow.value as? GithubUploadStatus.Finished ?: return@launch
            val latestIndex = latest.persistenceFailures.indexOfFirst {
                it.persistenceKey == issue.persistenceKey && it.link == issue.link
            }
            if (latestIndex < 0) {
                statusFlow.value = latest.copy(reconciliationInProgress = false)
                return@launch
            }
            val updated = latest.persistenceFailures.toMutableList()
            if (saved == true && reconciliationFailure == null) {
                forgetPersistenceFailure(issue)
                updated.removeAt(latestIndex)
            } else if (reconciliationFailure == null) {
                val stale = issue.copy(
                    message = UiStrings.upload_recovery_stale,
                    reconcile = null,
                )
                rememberPersistenceFailure(stale)
                updated[latestIndex] = stale
            } else {
                val retry = issue.copy(
                    message = if (saved == true) UiStrings.upload_recovery_cleanup_failed else UiStrings.upload_recovery_save_failed,
                )
                rememberPersistenceFailure(retry)
                updated[latestIndex] = retry
            }
            statusFlow.value = latest.copy(
                persistenceFailures = updated,
                reconciliationInProgress = false,
            )
        }
    }

    internal fun closeUploadStatus() {
        if ((statusFlow.value as? GithubUploadStatus.Finished)?.reconciliationInProgress == true) return
        val request = activeRequest
        val finished = statusFlow.value is GithubUploadStatus.Finished
        statusFlow.value = null
        activeRequest = null
        if (finished && request?.batch == true) request.onFinished?.invoke()
    }

    @Composable
    fun Render() {
        val cookieEditorVisible by cookieEditorVisibleFlow.collectAsStateWithLifecycle()
        val cookieDraft by cookieDraftFlow.collectAsStateWithLifecycle()
        val status by statusFlow.collectAsStateWithLifecycle()
        if (cookieEditorVisible) {
            GkAlertDialog(
                properties = DialogProperties(dismissOnClickOutside = false),
                onDismissRequest = ::dismissCookieEditor,
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(text = UiStrings.github_cookie_dialog_title)
                        GkIconButton(
                            imageVector = GkIcons.HelpOutline,
                            onClick = throttle(::openCookieHelp),
                        )
                    }
                },
                text = {
                    GkFormTextField(
                        value = cookieDraft,
                        onValueChange = ::updateCookieDraft,
                        placeholder = UiStrings.github_cookie_input_hint,
                        modifier = Modifier.fillMaxWidth().autoFocus(),
                        maxLines = 10,
                    )
                },
                confirmButton = {
                    GkActionButton(
                        enabled = activeRequest == null || cookieDraft.isNotBlank(),
                        onClick = ::saveCookie,
                    ) { Text(text = UiStrings.action_confirm) }
                },
                dismissButton = {
                    GkActionButton(onClick = ::dismissCookieEditor) {
                        Text(text = UiStrings.action_cancel)
                    }
                },
            )
        }
        when (val visibleStatus = if (cookieEditorVisible) null else status) {
            null -> Unit
            is GithubUploadStatus.Loading -> {
                GkAlertDialog(
                    properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
                    title = { Text(UiStrings.upload_file_progress) },
                    text = {
                        if (visibleStatus.batch) {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text(UiStrings.upload_batch_progress(
                                    visibleStatus.index,
                                    visibleStatus.total,
                                ))
                                Text(visibleStatus.label)
                                UploadProgress(visibleStatus.progress)
                            }
                        } else {
                            UploadProgress(visibleStatus.progress)
                        }
                    },
                    onDismissRequest = {},
                    confirmButton = {
                        GkActionButton(onClick = ::stopTask) { Text(UiStrings.upload_abort) }
                    },
                )
            }
            is GithubUploadStatus.Finished -> {
                GkAlertDialog(
                    properties = DialogProperties(
                        dismissOnBackPress = !visibleStatus.reconciliationInProgress,
                        dismissOnClickOutside = visibleStatus.links.isEmpty() &&
                            visibleStatus.persistenceFailures.isEmpty() &&
                            !visibleStatus.reconciliationInProgress,
                    ),
                    title = {
                        Text(when {
                            visibleStatus.persistenceFailures.isNotEmpty() ->
                                if (visibleStatus.persistenceFailures.all { it.link.isEmpty() }) {
                                    UiStrings.upload_recovery_unavailable
                                } else {
                                    UiStrings.upload_recovery_title
                                }
                            visibleStatus.cancelled -> UiStrings.upload_cancelled
                            visibleStatus.batch -> UiStrings.upload_batch_result
                            visibleStatus.remainingCount == 0 -> UiStrings.upload_complete
                            else -> UiStrings.upload_failed
                        })
                    },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (visibleStatus.batch) {
                                Text(UiStrings.upload_batch_summary(
                                    visibleStatus.links.size,
                                    visibleStatus.remainingCount,
                                ))
                            } else if (visibleStatus.remainingCount > 0) {
                                Text(visibleStatus.failures.firstOrNull()?.second ?: UiStrings.upload_failed)
                            }
                            if (visibleStatus.links.isNotEmpty()) {
                                GkCopyTextCard(
                                    text = if (visibleStatus.batch) visibleStatus.links.joinToString("\n")
                                    else visibleStatus.links.first(),
                                )
                            }
                            visibleStatus.failures.take(if (visibleStatus.batch) 5 else 1).forEach { (label, message) ->
                                Text("$label: $message", style = MiuixTheme.textStyles.footnote1)
                            }
                            visibleStatus.persistenceFailures.forEach { failure ->
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("${failure.label}: ${failure.message}", style = MiuixTheme.textStyles.footnote1)
                                    if (failure.reconcile != null) {
                                        GkActionButton(
                                            enabled = !visibleStatus.reconciliationInProgress,
                                            onClick = { reconcilePersistenceFailure(failure) },
                                        ) {
                                            Text(if (visibleStatus.reconciliationInProgress) {
                                                UiStrings.upload_recovery_in_progress
                                            } else {
                                                UiStrings.upload_recovery_action
                                            })
                                        }
                                    }
                                }
                            }
                        }
                    },
                    onDismissRequest = ::closeUploadStatus,
                    dismissButton = if (visibleStatus.cookieExpired) {
                        {
                            GkActionButton(onClick = ::showCookieEditor) {
                                Text(UiStrings.cookie_change)
                            }
                        }
                    } else null,
                    confirmButton = {
                        GkActionButton(
                            enabled = !visibleStatus.reconciliationInProgress,
                            onClick = ::closeUploadStatus,
                        ) { Text(UiStrings.action_close) }
                    },
                )
            }
        }
    }
}

@Composable
private fun UploadProgress(progress: Float) {
    val showExactProgress = progress > 0f && progress < 1f
    AnimatedContent(showExactProgress) { showExact ->
        if (showExact) {
            LinearProgressIndicator(progress = progress, modifier = Modifier.fillMaxWidth())
        } else {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
    }
}
