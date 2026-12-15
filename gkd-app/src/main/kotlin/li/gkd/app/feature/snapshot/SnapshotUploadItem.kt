package li.gkd.app.feature.snapshot

import li.gkd.app.data.GithubPoliciesAsset
import li.gkd.app.data.screenshotFile
import li.gkd.app.data.snapshot.SnapshotRepository
import li.gkd.app.data.snapshot.SnapshotUploadArchive
import li.gkd.app.data.snapshot.matchingSnapshotRecovery
import li.gkd.app.data.snapshot.snapshotUploadPersistenceKey
import li.gkd.app.store.GithubUploadRecoveryRecord
import li.gkd.app.ui.component.GithubUploadItem
import li.gkd.app.ui.component.SnapshotUploadRecovery
import li.gkd.app.util.IMPORT_SHORT_URL
import li.gkd.db.Snapshot
import java.io.File

fun createSnapshotUploadItem(
    snapshot: Snapshot,
    label: String,
    vm: SnapshotVm,
    replaceExisting: Boolean = false,
): GithubUploadItem = createSnapshotUploadItem(
    snapshot, label, replaceExisting,
    screenshot = { snapshot.screenshotFile },
    buildArchive = { vm.buildUploadArchive(snapshot) },
    releaseArchive = SnapshotRepository::releaseUploadArchive,
    markUploaded = vm::markUploaded,
)

internal fun createSnapshotUploadItem(
    snapshot: Snapshot,
    label: String,
    replaceExisting: Boolean,
    screenshot: () -> File,
    buildArchive: suspend () -> SnapshotUploadArchive,
    releaseArchive: suspend (File) -> Unit,
    markUploaded: suspend (Snapshot, Int, Long, Boolean, String?) -> Boolean,
): GithubUploadItem {
    val queuedVersion = screenshot().takeIf { it.isFile }?.lastModified()
    var archive: SnapshotUploadArchive? = null
    fun versionKey() = snapshotUploadPersistenceKey(
        snapshot, archive?.screenshotModifiedAt ?: queuedVersion, archive?.screenshotSha256,
    )
    val persistConfirmedAsset: suspend (GithubPoliciesAsset) -> Boolean = { asset ->
        val uploaded = checkNotNull(archive)
        markUploaded(snapshot, asset.id, uploaded.screenshotModifiedAt, replaceExisting, uploaded.screenshotSha256)
    }
    return GithubUploadItem(
        label = label,
        persistenceKeyProvider = ::versionKey,
        previousAssetId = snapshot.githubAssetId,
        getFile = { buildArchive().also { archive = it }.file },
        onSuccessResult = persistConfirmedAsset,
        reconcileConfirmedAsset = persistConfirmedAsset,
        snapshotRecovery = SnapshotUploadRecovery(
            findMatch = { records -> matchingSnapshotRecovery(records, snapshot, screenshot()) },
            confirmedRecord = { link ->
                val uploaded = checkNotNull(archive)
                GithubUploadRecoveryRecord(
                    versionKey(), link, snapshot.githubAssetId,
                    uploaded.screenshotModifiedAt, uploaded.screenshotSha256,
                )
            },
            reconcile = { record ->
                val assetId = record.link.takeIf { it.startsWith(IMPORT_SHORT_URL) }
                    ?.removePrefix(IMPORT_SHORT_URL)?.toIntOrNull()?.takeIf { it > 0 }
                val modifiedAt = record.screenshotModifiedAt
                assetId != null && modifiedAt != null && markUploaded(
                    snapshot.copy(githubAssetId = record.previousAssetId),
                    assetId, modifiedAt, record.previousAssetId != null, record.screenshotSha256,
                )
            },
        ),
        releaseFile = releaseArchive,
        showHref = { IMPORT_SHORT_URL + it.id },
    )
}
