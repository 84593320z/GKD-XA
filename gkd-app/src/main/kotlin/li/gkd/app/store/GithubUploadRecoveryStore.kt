package li.gkd.app.store

import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import li.gkd.app.util.FolderUtils
import li.gkd.app.util.json
import java.io.File
import java.io.IOException
import java.nio.file.Files

/** No local paths or app names. Older records may have only the version key and public asset IDs. */
@Serializable
internal data class GithubUploadRecoveryRecord(
    val persistenceKey: String,
    val link: String,
    val previousAssetId: Int? = null,
    val screenshotModifiedAt: Long? = null,
    val screenshotSha256: String? = null,
)

private val safeSnapshotPersistenceKey = Regex("snapshot:[0-9a-f]{64}")
private val safeScreenshotDigest = Regex("[0-9a-f]{64}")
private val publicSnapshotLink = Regex("https://i\\.gkd\\.li/i/[1-9][0-9]*")

private fun validateRecoveryRecord(record: GithubUploadRecoveryRecord) {
    require(safeSnapshotPersistenceKey.matches(record.persistenceKey)) { "Invalid snapshot recovery key" }
    require(publicSnapshotLink.matches(record.link)) { "Invalid public snapshot link" }
    require(record.previousAssetId == null || record.previousAssetId > 0) { "Invalid previous asset ID" }
    require(record.screenshotModifiedAt == null || record.screenshotModifiedAt >= 0) { "Invalid screenshot timestamp" }
    require(record.screenshotSha256 == null ||
        (record.screenshotModifiedAt != null && safeScreenshotDigest.matches(record.screenshotSha256))
    ) { "Invalid screenshot digest" }
}

/** A small write-ahead journal for confirmed remote assets awaiting local persistence. */
internal class GithubUploadRecoveryStore(
    private val file: File = FolderUtils.privateStoreFolder.resolve("github_upload_recovery.json"),
    private val syncParentDirectory: (File) -> Unit = ::syncDirectory,
) {
    companion object {
        private val fileMutex = Mutex()
    }

    fun load(): List<GithubUploadRecoveryRecord> {
        if (Files.notExists(file.toPath())) return emptyList()
        val records = json.decodeFromString<List<GithubUploadRecoveryRecord>>(file.readText())
        records.forEach(::validateRecoveryRecord)
        require(records.map { it.persistenceKey }.distinct().size == records.size) {
            "Duplicate snapshot recovery key"
        }
        return records
    }

    suspend fun pendingSnapshotRecords(): List<GithubUploadRecoveryRecord> = fileMutex.withLock {
        try {
            load()
        } catch (_: Exception) {
            // Retention cannot safely delete anything if the recovery journal is unreadable.
            throw IOException("Unable to read confirmed snapshot upload recovery records")
        }
    }

    suspend fun put(record: GithubUploadRecoveryRecord) {
        validateRecoveryRecord(record)
        fileMutex.withLock {
            val records = load().associateByTo(linkedMapOf()) { it.persistenceKey }
            records[record.persistenceKey] = record
            persist(records.values.toList())
        }
    }

    suspend fun remove(persistenceKey: String, link: String) {
        fileMutex.withLock {
            val records = load().associateByTo(linkedMapOf()) { it.persistenceKey }
            if (records[persistenceKey]?.link != link) return
            records.remove(persistenceKey)
            if (records.isEmpty()) {
                withContext(Dispatchers.IO) {
                    if (file.exists() && !file.delete()) throw IOException("Unable to delete snapshot recovery journal")
                    file.absoluteFile.parentFile?.let(syncParentDirectory)
                }
            } else {
                persist(records.values.toList())
            }
        }
    }

    private suspend fun persist(records: List<GithubUploadRecoveryRecord>) {
        val text = json.encodeToString(records)
        withContext(Dispatchers.IO) {
            val parent = file.absoluteFile.parentFile
            if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
                throw IOException("Unable to create snapshot recovery journal directory")
            }
            retryFileWrite {
                writeTextAtomically(file, text)
                parent?.let(syncParentDirectory)
            }
        }
    }
}

private fun syncDirectory(directory: File) {
    val descriptor = Os.open(directory.absolutePath, OsConstants.O_RDONLY, 0)
    try {
        Os.fsync(descriptor)
    } finally {
        Os.close(descriptor)
    }
}
