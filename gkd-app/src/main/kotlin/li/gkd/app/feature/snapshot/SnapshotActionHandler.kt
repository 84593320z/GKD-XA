package li.gkd.app.feature.snapshot

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import li.gkd.app.MainActivity
import li.gkd.app.MainViewModel
import li.gkd.app.data.snapshot.SnapshotRepository
import li.gkd.app.permission.PermissionStates
import li.gkd.app.text.UiStrings
import li.gkd.app.ui.share.launchUi
import li.gkd.app.util.LogUtils
import li.gkd.app.util.SystemDownloads
import li.gkd.app.util.ToastUtils.toast
import li.gkd.app.util.UriUtils
import li.gkd.db.Snapshot
import java.io.File

class SnapshotActionHandler(
    private val mainVm: MainViewModel,
    private val vm: SnapshotVm,
    private val onReplaced: (Long) -> Unit = {},
    private val onBeforeDelete: () -> Unit = {},
    private val onDeleteFailed: () -> Unit = {},
) {
    fun share(snapshot: Snapshot) {
        vm.scope.launchUi {
            val archive = vm.buildShareArchive(snapshot)
            try {
                MainActivity.awaitCurrentResumed().shareFile(archive, UiStrings.snapshot_share)
            } catch (e: CancellationException) {
                reportArchiveNotSaved(archive)
                throw e
            }
        }
    }

    fun saveToDownloads(snapshot: Snapshot) {
        vm.scope.launchUi {
            toast(UiStrings.saving_progress)
            val archive = vm.buildShareArchive(snapshot)
            val saved = try {
                consumeSnapshotArchiveWhenResumed(
                    archive = archive,
                    awaitResumed = { MainActivity.awaitCurrentResumed() },
                    consume = { activity, file ->
                        try {
                            activity.saveFileToDownloads(file)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            LogUtils.d(e)
                            false
                        }
                    },
                    delete = SnapshotRepository::deleteArchive,
                )
            } catch (e: CancellationException) {
                reportArchiveNotSaved(archive)
                throw e
            }
            if (!saved) reportArchiveNotSaved(archive)
        }
    }

    private fun reportArchiveNotSaved(archive: File) {
        LogUtils.d("快照导出未完成，压缩包已保留", archive.absolutePath)
        toast(UiStrings.snapshot_export_not_saved, forced = true)
    }

    suspend fun saveSelectedToDownloads(snapshots: List<Snapshot>): Int? {
        if (!mainVm.permissionRequests.ensurePermissions(PermissionStates.writeExternalStorage)) return null
        toast(UiStrings.saving_progress)
        var savedCount = 0
        snapshots.forEach { snapshot ->
            try {
                val archive = vm.buildShareArchive(snapshot)
                val saved = consumeSnapshotArchiveOnSuccess(
                    archive = archive,
                    consume = { file ->
                        try {
                            SystemDownloads.save(file) != null
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            LogUtils.d(e)
                            false
                        }
                    },
                    delete = SnapshotRepository::deleteArchive,
                )
                if (saved) {
                    savedCount++
                } else {
                    LogUtils.d("快照导出未完成，压缩包已保留", archive.absolutePath)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogUtils.d(e)
            }
        }
        return savedCount
    }

    fun upload(snapshot: Snapshot, replaceExisting: Boolean = false) {
        val title = if (replaceExisting) UiStrings.snapshot_reupload else UiStrings.snapshot_generate_link
        vm.scope.launchUi {
            if (!mainVm.dialogRequests.confirm(
                    title = title,
                    text = UiStrings.snapshot_upload_privacy_warning,
                    confirmText = title,
                )) return@launchUi
            val uploadItem = createSnapshotUploadItem(snapshot, snapshot.appId, vm, replaceExisting)
            if (!mainVm.githubUpload.startTask(uploadItem)) toast(UiStrings.upload_busy)
        }
    }

    fun saveToAlbum(snapshot: Snapshot) {
        vm.scope.launchUi {
            toast(UiStrings.saving_progress)
            if (!mainVm.permissionRequests.ensurePermissions(
                    PermissionStates.writeExternalStorage,
                )) return@launchUi
            toast(if (vm.saveScreenshotToAlbum(snapshot)) UiStrings.save_success else UiStrings.save_failed)
        }
    }

    suspend fun saveSelectedToAlbum(snapshots: List<Snapshot>): Int? {
        if (!mainVm.permissionRequests.ensurePermissions(PermissionStates.writeExternalStorage)) return null
        toast(UiStrings.saving_progress)
        var savedCount = 0
        snapshots.forEach { snapshot ->
            try {
                if (vm.saveScreenshotToAlbum(snapshot)) savedCount++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogUtils.d(e)
            }
        }
        return savedCount
    }

    fun replace(snapshot: Snapshot) {
        vm.scope.launchUi {
            val uri = mainVm.activityResults.pickImage() ?: return@launchUi
            val newBytes = withContext(Dispatchers.IO) { UriUtils.uri2Bytes(uri) }
            if (vm.replaceScreenshot(snapshot, newBytes)) {
                onReplaced(snapshot.id)
                toast(UiStrings.screenshot_replace_success)
            } else {
                toast(UiStrings.screenshot_size_mismatch)
            }
        }
    }

    fun delete(snapshot: Snapshot) {
        mainVm.confirmDelete(
            title = UiStrings.snapshot_delete,
            text = UiStrings.snapshot_delete_confirmation,
        ) {
            onBeforeDelete()
            try {
                vm.deleteSnapshot(snapshot)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onDeleteFailed()
                throw e
            }
            toast(UiStrings.delete_success)
        }
    }
}
