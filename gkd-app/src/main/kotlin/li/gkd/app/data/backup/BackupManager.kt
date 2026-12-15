package li.gkd.app.data.backup

import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import li.gkd.app.data.RawSubscription
import li.gkd.app.data.settings.decodeBackupAppList
import li.gkd.app.data.subscription.SubscriptionBodyChange
import li.gkd.app.data.subscription.SubscriptionFileStore
import li.gkd.app.data.subscription.SubscriptionPersistence
import li.gkd.app.data.subscription.SubscriptionRepository
import li.gkd.app.data.subscription.SubscriptionResult
import li.gkd.app.data.subscription.nextSubscriptionMtime
import li.gkd.app.store.AppStore
import li.gkd.app.text.UiStrings
import li.gkd.app.util.ExportFileNames
import li.gkd.app.util.FolderUtils
import li.gkd.app.util.LogUtils
import li.gkd.app.util.ZipUtils
import li.gkd.app.util.json
import li.gkd.db.Db
import li.gkd.db.LOCAL_SUBS_ID
import li.gkd.db.SubsItem
import li.gkd.db.SubscriptionConfigSnapshot
import li.gkd.db.Snapshot
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption.WRITE
import java.util.zip.ZipException
import java.util.zip.ZipFile

internal fun backupDatabaseSnapshot(database: SubscriptionConfigSnapshot, failedIds: Set<Long>): SubscriptionConfigSnapshot =
    database.copy(subsItems = database.subsItems.map { if (it.id in failedIds) it.copy(enable = false) else it })

internal fun backupSubscriptionBodies(
    loaded: Map<Long, RawSubscription>,
    failedIds: Set<Long>,
    rows: List<SubsItem>,
): List<RawSubscription> {
    // Keep failures absent even if a stale cached body exists or an earlier restore left a
    // placeholder on disk. Only a real body can take an item out of the restore queue.
    val items = rows.associateBy { it.id }
    return loaded.values.filterNot { it.id in failedIds || it.isRecoveryPlaceholderFor(items[it.id]) }
}

internal fun backupConflictNames(conflictingIds: Set<Long>, archived: List<RawSubscription>): List<String> {
    if (conflictingIds.isEmpty()) return emptyList()
    val names = archived.associate { it.id to it.name }
    return conflictingIds.map { id ->
        names[id]?.takeIf { it.isNotBlank() } ?: UiStrings.subscription_id_description(id)
    }
}

private data class CapturedBackup(val entries: Map<String, String>, val missingBodyCount: Int)

private data class PublishedBackup(val archive: File, val missingBodyCount: Int) {
    /** Wait for the UI only after releasing the backup and repository locks. */
    suspend fun report(onIncomplete: suspend (Int) -> Unit): File {
        if (missingBodyCount > 0) {
            try {
                onIncomplete(missingBodyCount)
            } catch (failure: Throwable) {
                // A cancelled dialog must not strand a private export in the shared cache.
                FolderUtils.deleteSharedFile(archive)
                throw failure
            }
        }
        return archive
    }
}

/** Refresh after commit so a failed or cancelled download leaves its disabled row and overrides intact. */
internal suspend fun BackupImportResult.refreshPendingSubscriptions(
    refresh: suspend (SubsItem) -> SubscriptionResult,
): BackupImportResult {
    if (refreshError != null || pendingRefreshItems.isEmpty()) return this
    val pending = pendingRefreshItems.toMutableSet()
    for (item in pendingRefreshItems) {
        try {
            currentCoroutineContext().ensureActive()
            if (refresh(item) is SubscriptionResult.Success) pending.remove(item)
        } catch (_: CancellationException) {
            break
        } catch (e: Exception) {
            LogUtils.d("备份订阅刷新失败 subsId=${item.id} error=${e::class.simpleName}")
        }
    }
    return copy(pendingRefreshItems = pending.toList())
}

internal fun publishBackupZip(
    directory: File,
    stem: String,
    pruneHistory: Boolean,
    writeZip: (File) -> Unit,
): File {
    val staged = File.createTempFile(".gkd-backup-", ".tmp", directory)
    try {
        writeZip(staged)
        FileChannel.open(staged.toPath(), WRITE).use { it.force(true) }
        val archive = ExportFileNames.publish(staged, stem, "zip")
        if (pruneHistory) {
            // Incomplete archives left by older versions must not displace a usable backup.
            directory.listFiles().orEmpty().asSequence()
                .filter { it != archive && it.isFile && it.extension == "zip" }
                .sortedByDescending { it.lastModified() }
                .filter { file ->
                    try {
                        ZipFile(file).use { true }
                    } catch (_: ZipException) {
                        file.delete()
                        false
                    } catch (_: IOException) {
                        false
                    }
                }
                .drop(2).forEach { it.delete() }
        }
        return archive
    } finally {
        staged.delete()
    }
}

internal fun diagnosticSnapshotDirectoryIds(rows: List<Snapshot>): List<Long> = rows.map { it.id }

/** Notify snapshot selection only when its diagnostic page was actually admitted by the budget. */
internal inline fun <reified T> writeDiagnosticPage(
    target: File,
    budget: DiagnosticBudget,
    json: kotlinx.serialization.json.Json,
    rows: List<T>,
    onIncluded: (List<T>) -> Unit,
): Boolean {
    val admitted = budget.writeJson(target, json, rows)
    if (admitted) onIncluded(rows)
    return admitted
}

/** Serialize diagnostic DB output through DiagnosticBudget.writeJson and its redaction pass. */
internal fun writeDiagnosticDatabaseSnapshot(
    target: File,
    budget: DiagnosticBudget,
    json: kotlinx.serialization.json.Json,
    snapshot: SubscriptionConfigSnapshot,
): Boolean = budget.writeJson(target, json, BackupDatabaseData.fromSnapshot(snapshot))

internal data class PreparedBackup(
    val dbData: SubscriptionConfigSnapshot?,
    val storeEntries: Map<String, String>,
    val subscriptions: List<RawSubscription>,
)

data class BackupImportPreview internal constructor(
    val subscriptionCount: Int,
    val localSubscriptionCount: Int,
    val updateUrlHosts: List<String>,
    val aiProviderHosts: List<String>,
    val importedAiEnabled: Boolean,
    val importedAiHasApiKey: Boolean,
    val localUpdateUrlHosts: List<String>,
    val localAiProviderHosts: List<String>,
    val localAiEnabled: Boolean,
    val localAiHasApiKey: Boolean,
    val aiConfigurationChanged: Boolean,
    val aiActiveProviderChanged: Boolean,
    val settingChanges: List<String>,
    val subscriptionSwitchChanges: Int,
    internal val prepared: PreparedBackup,
)

object BackupManager {
    private val mutationMutex = Mutex()

    val aiImportConsentDisclosure: String
        get() = UiStrings.backup_more_ai_consent(
            UiStrings.backup_import_ai_confirm,
            UiStrings.backup_import_ai_keep,
        )

    fun importPreviewDisclosure(preview: BackupImportPreview): String = buildString {
        val localUpdateHosts = preview.localUpdateUrlHosts.joinToString().ifBlank { UiStrings.backup_more_none }
        val updateHosts = preview.updateUrlHosts.joinToString().ifBlank { UiStrings.backup_more_none }
        val localAiHosts = preview.localAiProviderHosts.joinToString().ifBlank { UiStrings.backup_more_none }
        val aiHosts = preview.aiProviderHosts.joinToString().ifBlank { UiStrings.backup_more_none }
        val localAiState = if (preview.localAiEnabled) UiStrings.turned_on else UiStrings.turned_off
        val aiState = if (preview.importedAiEnabled) UiStrings.turned_on else UiStrings.turned_off
        val localKeyState = if (preview.localAiHasApiKey) UiStrings.backup_more_key_set else UiStrings.not_configured
        val keyState = if (preview.importedAiHasApiKey) UiStrings.backup_more_key_set else UiStrings.not_configured
        append(UiStrings.backup_more_preview_subscriptions(
            preview.localSubscriptionCount,
            preview.subscriptionCount,
            preview.subscriptionSwitchChanges,
        )).append('\n')
        append(UiStrings.backup_more_preview_update_hosts(localUpdateHosts, updateHosts)).append('\n')
        append(UiStrings.backup_more_preview_ai(localAiState, aiState, localKeyState, keyState, localAiHosts, aiHosts)).append('\n')
        if (preview.aiConfigurationChanged) append(UiStrings.backup_more_preview_ai_config).append('\n')
        if (preview.aiActiveProviderChanged) append(UiStrings.backup_more_preview_ai_provider).append('\n')
        append(UiStrings.backup_more_preview_settings).append('\n')
        append(preview.settingChanges.joinToString("\n").ifBlank { UiStrings.backup_more_none })
    }

    internal fun changedSettingsSummary(importedEntries: Map<String, String>, localEntries: Map<String, String>): List<String> =
        changedStoreSettingsSummary(importedEntries, localEntries) +
            changedRestoredSettingSummary(importedEntries, localEntries)

    private fun changedStoreSettingsSummary(importedEntries: Map<String, String>, localEntries: Map<String, String>): List<String> {
        fun settings(entries: Map<String, String>) = runCatching {
            entries["store.json"]?.let { json.parseToJsonElement(it) as? kotlinx.serialization.json.JsonObject }
        }.getOrNull()
        val imported = settings(importedEntries) ?: return emptyList()
        val local = settings(localEntries) ?: return emptyList()
        val labels = mapOf(
            "enableAutomator" to UiStrings.backup_more_enable_automator,
            "automatorMode" to UiStrings.backup_more_automator_mode,
            "enableMatch" to UiStrings.backup_more_enable_match,
            "enableStatusService" to UiStrings.backup_more_status_service,
            "excludeFromRecents" to UiStrings.backup_more_hide_recents,
            "captureScreenshot" to UiStrings.backup_more_capture_screenshot,
            "screenshotTargetAppId" to UiStrings.backup_more_screenshot_target,
            "screenshotEventSelector" to UiStrings.backup_more_screenshot_selector,
            "httpServerPort" to UiStrings.backup_more_http_port,
            "updateSubsInterval" to UiStrings.backup_more_update_interval,
            "autoRefreshLastAttempt" to UiStrings.backup_more_last_refresh,
            "captureVolumeChange" to UiStrings.backup_more_capture_volume,
            "toastWhenClick" to UiStrings.backup_more_tap_notification,
            "actionToast" to UiStrings.backup_more_tap_text,
            "autoClearMemorySubs" to UiStrings.backup_more_clear_memory_subscriptions,
            "hideSnapshotStatusBar" to UiStrings.backup_more_hide_status_bar,
            "autoSaveSnapshotToDownloads" to UiStrings.backup_more_auto_save_snapshots,
            "enableDarkTheme" to UiStrings.backup_more_dark_theme,
            "enableDynamicColor" to UiStrings.backup_more_dynamic_color,
            "miuixBlurPreference" to UiStrings.backup_more_blur_preference,
            "enableMiuixBlur" to UiStrings.backup_more_blur,
            "useFloatingNavBar" to UiStrings.backup_more_floating_navigation,
            "enableLiquidGlass" to UiStrings.backup_more_liquid_glass,
            "enablePredictiveBack" to UiStrings.settings_predictive_back,
            "useSystemToast" to UiStrings.backup_more_system_toast,
            "actionTipStyle" to UiStrings.backup_more_tip_style,
            "actionTipLiveDurationSec" to UiStrings.backup_more_tip_duration,
            "useCustomNotifText" to UiStrings.backup_more_custom_notification,
            "customNotifTitle" to UiStrings.backup_more_notification_title,
            "customNotifText" to UiStrings.backup_more_notification_text,
            "updateChannel" to UiStrings.backup_more_update_channel,
            "appSort" to UiStrings.backup_more_app_sort,
            "showBlockApp" to UiStrings.backup_more_show_allowlisted_apps,
            "appRuleSort" to UiStrings.backup_more_app_rule_sort,
            "subsAppSort" to UiStrings.backup_more_subscription_app_sort,
            "subsCategorySort" to UiStrings.backup_more_subscription_category_sort,
            "subsAppShowUninstall" to UiStrings.backup_more_subscription_show_uninstalled,
            "subsAppGroupType" to UiStrings.backup_more_subscription_app_grouping,
            "subsCategoryGroupType" to UiStrings.backup_more_subscription_category_grouping,
            "subsAppShowBlock" to UiStrings.backup_more_subscription_show_allowlisted_apps,
            "subsCategoryShowBlock" to UiStrings.backup_more_category_show_allowlisted_apps,
            "subsExcludeSort" to UiStrings.backup_more_exclusion_sort,
            "subsExcludeShowBlockApp" to UiStrings.backup_more_exclusion_show_allowlisted_apps,
            "subsExcludeShowInnerDisabledApp" to UiStrings.backup_more_show_disabled_apps,
            "subsPowerWarn" to UiStrings.backup_more_power_warning,
            "enableBlockA11yAppList" to UiStrings.backup_more_a11y_allowlist,
            "blockA11yAppListFollowMatch" to UiStrings.backup_more_a11y_follow_apps,
            "a11yAppSort" to UiStrings.backup_more_a11y_app_sort,
            "a11yScopeAppSort" to UiStrings.backup_more_a11y_scope_sort,
            "appGroupType" to UiStrings.backup_more_app_grouping,
            "a11yAppGroupType" to UiStrings.backup_more_a11y_app_grouping,
            "a11yScopeAppGroupType" to UiStrings.backup_more_a11y_scope_grouping,
            "subsExcludeAppGroupType" to UiStrings.backup_more_exclusion_grouping,
            "showDisabledRule" to UiStrings.backup_more_show_disabled_rules,
            "snapshotDisplayMode" to UiStrings.backup_more_snapshot_display,
        )
        return labels.mapNotNull { (key, label) ->
            val localValue = local[key]?.toString()
            val importedValue = imported[key]?.toString()
            if (localValue == importedValue) return@mapNotNull null
            fun state(value: String?): String? = when (value) {
                "true" -> UiStrings.turned_on
                "false" -> UiStrings.turned_off
                else -> null
            }
            val localState = state(localValue)
            val importedState = state(importedValue)
            if (localState != null || importedState != null) {
                UiStrings.backup_more_changed_value(
                    label,
                    localState ?: UiStrings.not_configured,
                    importedState ?: UiStrings.not_configured,
                )
            } else {
                UiStrings.backup_more_changed(label)
            }
        }
    }

    private fun changedRestoredSettingSummary(
        importedEntries: Map<String, String>,
        localEntries: Map<String, String>,
    ): List<String> {
        val changes = mutableListOf<String>()
        if ("action_count.txt" in importedEntries) {
            fun actionCount(entries: Map<String, String>): Long? = entries["action_count.txt"]
                ?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
            val importedCount = actionCount(importedEntries)
            val localCount = actionCount(localEntries)
            if (importedCount != localCount || importedCount == null) {
                if (importedCount != null && localCount != null) {
                    changes += UiStrings.backup_more_changed_value(
                        UiStrings.backup_more_action_count,
                        localCount,
                        importedCount,
                    )
                } else {
                    changes += UiStrings.backup_more_changed(UiStrings.backup_more_action_count)
                }
            }
        }
        val appListLabels = linkedMapOf(
            "block_match_app_list.txt" to UiStrings.backup_more_match_allowlist,
            "block_a11y_app_list.txt" to UiStrings.backup_more_a11y_allowlist,
            "a11y_scope_app_list.txt" to UiStrings.backup_more_a11y_scope_apps,
        )
        appListLabels.forEach { (filename, label) ->
            if (filename !in importedEntries) return@forEach
            val importedApps = runCatching { decodeBackupAppList(importedEntries.getValue(filename)) }.getOrNull()
            val localApps = localEntries[filename]?.let { text ->
                runCatching { decodeBackupAppList(text) }.getOrNull()
            }
            if (importedApps == null || importedApps != localApps) {
                if (importedApps != null && localApps != null) {
                    changes += UiStrings.backup_more_changed_list(label, localApps.size, importedApps.size)
                } else {
                    changes += UiStrings.backup_more_changed(label)
                }
            }
        }
        return changes
    }

    private fun countChangedSubscriptionSwitches(imported: SubscriptionConfigSnapshot?, local: SubscriptionConfigSnapshot): Int {
        val localById = local.subsItems.associateBy { it.id }
        return imported?.subsItems.orEmpty().count { item -> localById[item.id]?.let { it.enable != item.enable || it.enableUpdate != item.enableUpdate } == true }
    }

    suspend fun importWithConsent(
        uri: Uri,
        confirmImport: suspend (BackupImportPreview) -> Boolean,
        confirmAi: suspend () -> Boolean,
        beforeApply: suspend () -> Unit = {},
    ): BackupImportResult? {
        val preview = prepareImport(uri)
        if (!confirmImport(preview)) return null
        val includeAi = confirmAi()
        beforeApply()
        return withContext(Dispatchers.IO) { applyImport(preview, includeAi) }
    }

    suspend fun exportData(onIncomplete: suspend (Int) -> Unit = {}): File = mutationMutex.withLock {
        withContext(Dispatchers.IO) { exportLocked(FolderUtils.sharedDir) }
    }.report(onIncomplete)

    /** A point-in-time settings/subscription/DB image; no live SQLite or WAL files are copied. */
    suspend fun captureEntries(): Map<String, String> =
        mutationMutex.withLock { captureEntriesLocked().entries }

    private suspend fun captureEntriesLocked(): CapturedBackup =
        SubscriptionRepository.withBackupSnapshot { snapshot ->
            // The transaction prevents DB writers while the settings lock captures all values.
            Db.withTransaction {
                val database = Db.subscriptionConfigStore.capture()
                val bodies = backupSubscriptionBodies(snapshot.subscriptions, snapshot.loadErrors.keys, database.subsItems)
                val missing = database.subsItems.mapTo(mutableSetOf()) { it.id }
                bodies.forEach { missing.remove(it.id) }
                val entries = buildMap {
                    AppStore.exportBackupEntries().forEach { (filename, text) -> put("store/$filename", text) }
                    put("db.json", BackupFormat.encode(BackupDatabaseData.fromSnapshot(backupDatabaseSnapshot(database, missing))))
                    if (missing.isNotEmpty()) {
                        put("backup-warning.txt", UiStrings.backup_export_missing_bodies(missing.size))
                    }
                    bodies.forEach { subs ->
                        put("subscription/${subs.id}.json", json.encodeToString(subs))
                    }
                }
                CapturedBackup(entries, missing.size)
            }
        }

    /** Diagnostics never build the lossless backup Map or query unbounded config tables. */
    internal suspend fun writeDiagnostics(
        directory: File, budget: DiagnosticBudget, snapshotSince: Long?, capturedAt: Long,
    ): List<Long> = mutationMutex.withLock {
        val selectedSnapshotIds = mutableListOf<Long>()
        // Already published immutable values; each value is encoded under the remaining budget.
        budget.writeJson(directory.resolve("store/store.json"), json, AppStore.storeFlow.value)
        budget.writeJson(directory.resolve("store/action_count.txt"), json, AppStore.actionCountFlow.value)
        budget.writeJson(directory.resolve("store/block_match_app_list.json"), json, AppStore.blockMatchAppListFlow.value)
        budget.writeJson(directory.resolve("store/block_a11y_app_list.json"), json, AppStore.blockA11yAppListFlow.value)
        budget.writeJson(directory.resolve("store/a11y_scope_app_list.json"), json, AppStore.a11yScopeAppListFlow.value)
        Db.withTransaction {
            // Five bounded tables, at most two 1024-character fields per row.
            val configRows = minOf(50L, budget.availableTextBytes / (5L * 16_384)).toInt()
            if (configRows == 0) budget.omit() else {
                val config = Db.subscriptionConfigStore.captureForDiagnostics(configRows)
                writeDiagnosticDatabaseSnapshot(directory.resolve("db.json"), budget, json, config)
            }
            writeDiagnosticPages(directory, "action_log", budget) { limit, offset ->
                Db.actionLogDao.queryForDiagnostics(limit, offset)
            }
            writeDiagnosticPages(directory, "activity_log", budget) { limit, offset ->
                Db.activityLogDao.queryForDiagnostics(limit, offset)
            }
            writeDiagnosticPages(directory, "a11y_event_log", budget) { limit, offset ->
                Db.a11yEventLogDao.queryForDiagnostics(limit, offset)
            }
            if (snapshotSince != null) writeDiagnosticPages(
                directory, "snapshot", budget,
                onPage = { rows -> selectedSnapshotIds.addAll(diagnosticSnapshotDirectoryIds(rows)) },
            ) { limit, offset ->
                Db.snapshotDao.queryForDiagnostics(limit, snapshotSince, capturedAt, offset)
            }
        }
        // A published snapshot does not reload/encode all subscription files before the budget applies.
        SubscriptionRepository.awaitSnapshot().subscriptions.values.forEach { subs ->
            budget.writeJson(directory.resolve("subscription/${subs.id}.json"), json, subs)
        }
        selectedSnapshotIds.toList()
    }

    private suspend inline fun <reified T> writeDiagnosticPages(
        directory: File, name: String, budget: DiagnosticBudget,
        onPage: (List<T>) -> Unit = {},
        query: (limit: Int, offset: Int) -> List<T>,
    ) {
        var offset = 0
        while (offset < 500) {
            // Reserve a conservative query materialization allowance before invoking Room.
            val limit = minOf(50L, (500 - offset).toLong(), budget.availableTextBytes / 32_768).toInt()
            if (limit == 0) { budget.omit(); return }
            val rows = query(limit, offset)
            writeDiagnosticPage(
                target = directory.resolve("diagnostics/$name-$offset.json"),
                budget = budget,
                json = json,
                rows = rows,
                onIncluded = onPage,
            )
            if (rows.size < limit) return
            offset += rows.size
        }
    }

    suspend fun createPreUpgradeBackup(onIncomplete: suspend (Int) -> Unit = {}): File = mutationMutex.withLock {
        withContext(Dispatchers.IO) {
            val directory = li.gkd.app.app.noBackupFilesDir.resolve("pre-upgrade-backups")
            check(directory.isDirectory || directory.mkdirs()) { "Cannot create pre-upgrade backup directory" }
            exportLocked(directory, pruneHistory = true)
        }
    }.report(onIncomplete)

    private suspend fun exportLocked(directory: File, pruneHistory: Boolean = false): PublishedBackup {
        val backup = captureEntriesLocked()
        val tempDir = FolderUtils.createGkdTempDir()
        try {
            backup.entries.forEach { (path, text) ->
                tempDir.resolve(path).apply { parentFile?.mkdirs(); writeText(text) }
            }
            val stem = "gkd-backup-${ExportFileNames.timestamp(System.currentTimeMillis())}"
            val archive = publishBackupZip(directory, stem, pruneHistory) { staged ->
                if (!ZipUtils.zipFiles(tempDir.listFiles().orEmpty().toList(), staged)) {
                    throw IOException(UiStrings.backup_compress_failed)
                }
            }
            return PublishedBackup(archive, backup.missingBodyCount)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    suspend fun prepareImport(uri: Uri): BackupImportPreview = withContext(Dispatchers.IO) {
        val tempDir = FolderUtils.createGkdTempDir()
        try {
            val zipFile = tempDir.resolve("file.zip")
            val unzipDir = tempDir.resolve("unzip")
            try {
                BackupArchiveReader.extract(uri, zipFile, unzipDir)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SecurityException) {
                LogUtils.d("importBackUpData.openFile", e)
                throw IllegalArgumentException(UiStrings.backup_reselect_file, e)
            } catch (e: Exception) {
                LogUtils.d("importBackUpData.unzipFile", e)
                throw IllegalArgumentException(UiStrings.backup_invalid_archive, e)
            }
            zipFile.delete()
            val prepared = prepareBackup(unzipDir)
            currentCoroutineContext().ensureActive()
            val imported = prepared.storeEntries["store.json"]
                ?.let { json.decodeFromString<li.gkd.app.data.settings.SettingsStore>(it) }
            val providers = imported?.aiProviders.orEmpty() + listOfNotNull(imported?.aiConfig)
            val localStore = AppStore.storeFlow.value
            val localProviders = localStore.aiProviders + listOfNotNull(localStore.aiConfig)
            val localSubscriptionConfig = Db.withTransaction { Db.subscriptionConfigStore.capture() }
            val archivedItems = completeSubscriptionMetadata(prepared.dbData, prepared.subscriptions).subsItems
            val archivedUrls = archivedItems.mapNotNull { it.updateUrl } + prepared.subscriptions.mapNotNull { it.updateUrl }
            BackupImportPreview(
                subscriptionCount = archivedItems.size,
                updateUrlHosts = archivedUrls.mapNotNull(::urlHost).distinct().sorted(),
                aiProviderHosts = providers.mapNotNull { urlHost(it.apiUrl) }.distinct().sorted(),
                importedAiEnabled = imported?.aiEnable ?: false,
                importedAiHasApiKey = providers.any { it.apiKey.isNotBlank() },
                localUpdateUrlHosts = localSubscriptionConfig.subsItems.mapNotNull { it.updateUrl?.let(::urlHost) }.distinct().sorted(),
                localSubscriptionCount = localSubscriptionConfig.subsItems.size,
                localAiProviderHosts = localProviders.mapNotNull { urlHost(it.apiUrl) }.distinct().sorted(),
                localAiEnabled = localStore.aiEnable,
                localAiHasApiKey = localProviders.any { it.apiKey.isNotBlank() },
                aiConfigurationChanged = imported?.aiConfig != localStore.aiConfig || imported?.aiProviders != localStore.aiProviders,
                aiActiveProviderChanged = imported?.aiActiveProviderId != localStore.aiActiveProviderId,
                settingChanges = changedSettingsSummary(prepared.storeEntries, AppStore.exportBackupEntries()),
                subscriptionSwitchChanges = countChangedSubscriptionSwitches(prepared.dbData, localSubscriptionConfig),
                prepared = prepared,
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private suspend fun applyImport(preview: BackupImportPreview, includeAi: Boolean = false): BackupImportResult {
        var committed: BackupImportResult? = null
        return try {
            val imported = mutationMutex.withLock {
                currentCoroutineContext().ensureActive()
                withContext(NonCancellable) {
                    val result = applyPreparedBackup(preview.prepared, includeAi)
                    result.value.copy(refreshError = result.refreshError).also { committed = it }
                }
            }
            imported.refreshPendingSubscriptions { item ->
                SubscriptionRepository.addOrModifyRemote(checkNotNull(item.updateUrl), oldItem = item)
            }
        } catch (cancelled: CancellationException) {
            committed ?: throw cancelled
        }
    }

    private fun urlHost(url: String): String? = runCatching { URI(url).host?.lowercase() }.getOrNull()

    internal fun selectImportStoreEntries(
        importedEntries: Map<String, String>,
        localEntries: Map<String, String>,
        includeAi: Boolean = false,
    ): Map<String, String> = if (includeAi) importedEntries else mergeLocalAiSettings(importedEntries, localEntries)

    internal fun mergeLocalAiSettings(
        importedEntries: Map<String, String>,
        localEntries: Map<String, String>,
    ): Map<String, String> {
        val imported = importedEntries["store.json"] ?: return importedEntries
        val local = localEntries["store.json"] ?: return importedEntries
        val importedJson = json.parseToJsonElement(imported) as? kotlinx.serialization.json.JsonObject ?: return importedEntries
        val localJson = json.parseToJsonElement(local) as? kotlinx.serialization.json.JsonObject ?: return importedEntries
        val keys = listOf("aiEnable", "aiConfig", "aiProviders", "aiActiveProviderId")
        val merged = importedJson.toMutableMap()
        keys.forEach { key ->
            if (key in localJson) merged[key] = localJson.getValue(key) else merged.remove(key)
        }
        return importedEntries + ("store.json" to json.encodeToString(kotlinx.serialization.json.JsonObject(merged)))
    }

    private suspend fun applyPreparedBackup(prepared: PreparedBackup, includeAi: Boolean = false): BackupCommitResult<BackupImportResult> =
        SubscriptionRepository.withBackupTransaction(prepared.subscriptions) { archivedSubscriptions ->
            AppStore.withBackupRestore(entries = {
                selectImportStoreEntries(prepared.storeEntries, AppStore.exportBackupEntries(), includeAi)
            }) { recordSettingsRestore ->
                SubscriptionPersistence.withBodyTransaction { journal ->
                    val current = Db.subscriptionConfigStore.capture()
                    val plan = planSubscriptionRestore(
                        database = completeSubscriptionMetadata(prepared.dbData, archivedSubscriptions),
                        subscriptions = archivedSubscriptions,
                        existing = current,
                        hasExistingBody = journal::hasExistingBody,
                        readLocalPlaceholder = {
                            if (journal.hasLegacySidecar(LOCAL_SUBS_ID)) null
                            else SubscriptionFileStore.readSmallBody(LOCAL_SUBS_ID, maxBytes = 4096)
                        },
                    )
                    if (plan.conflictingIds.isNotEmpty()) {
                        LogUtils.d("保留现有同 ID 订阅及配置", "count=" + plan.conflictingIds.size)
                    }
                    val currentItems = current.subsItems.associateBy { it.id }
                    val importItems = plan.database.subsItems.map { archived ->
                        val previous = currentItems[archived.id] ?: return@map archived
                        // Only the automatically-created pristine local placeholder may be replaced.
                        archived.copy(
                            ctime = previous.ctime,
                            order = previous.order,
                            mtime = nextSubscriptionMtime(previous.mtime),
                        ).also { Db.subsItemDao.upsert(it) }
                    }
                    val itemsById = importItems.associateBy { it.id }
                    val skippedConfigs = Db.subscriptionConfigStore.merge(plan.database.copy(
                        subsItems = importItems.filterNot { it.id in currentItems },
                    ))
                    journal.stageAndInstall(plan.subscriptions.map { body ->
                        SubscriptionBodyChange(
                            id = body.id,
                            previousMtime = currentItems[body.id]?.mtime,
                            nextMtime = itemsById.getValue(body.id).mtime,
                            body = body,
                        )
                    })
                    recordSettingsRestore()
                    BackupImportResult(
                        skippedCount = plan.skippedOrphanConfigs + skippedConfigs,
                        conflictingSubscriptions = backupConflictNames(plan.conflictingIds, archivedSubscriptions),
                        pendingRefreshItems = plan.pendingRefreshItems,
                    )
                }
            }
        }

    private suspend fun prepareBackup(unzipDir: File): PreparedBackup =
        withContext(Dispatchers.IO) {
            val dbFile = unzipDir.resolve("db.json")
            val dbData = if (dbFile.exists() && dbFile.isFile) {
                val text = dbFile.readText()
                withContext(Dispatchers.Default) { BackupFormat.decode(text).toSnapshot() }
            } else {
                null
            }
            val storeEntries = AppStore.backupFilenames.mapNotNull { filename ->
                val file = unzipDir.resolve("store/$filename")
                if (!file.exists() || !file.isFile) return@mapNotNull null
                filename to file.readText()
            }
            val subsDir = unzipDir.resolve("subscription")
            val subscriptions = if (subsDir.exists() && subsDir.isDirectory) {
                (subsDir.listFiles { file ->
                    file.isFile && file.name.endsWith(".json")
                } ?: emptyArray()).filterNotNull().sortedBy { it.name }.map { file ->
                    val fileId = file.nameWithoutExtension.toLongOrNull()
                        ?: error(UiStrings.subscription_invalid_filename(file.name))
                    val text = file.readText()
                    withContext(Dispatchers.Default) { json.decodeFromString<RawSubscription>(text) }.also { subscription ->
                        require(subscription.id == fileId) {
                            UiStrings.subscription_file_id_mismatch_detail(fileId, subscription.id)
                        }
                    }
                }.also { list ->
                    require(list.map { it.id }.distinct().size == list.size) {
                        UiStrings.backup_duplicate_subscription_id
                    }
                }
            } else {
                emptyList()
            }
            PreparedBackup(
                dbData = dbData,
                storeEntries = storeEntries.toMap(),
                subscriptions = subscriptions,
            )
        }
}
