package li.gkd.app.data.snapshot

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import li.gkd.app.text.UiStrings
import li.gkd.app.data.ComplexSnapshot
import li.gkd.app.snapshot.SnapshotFileLayout
import li.gkd.app.snapshot.nextMonotonicSnapshotId
import li.gkd.app.snapshot.commitSnapshotDirectory
import li.gkd.app.store.GithubUploadRecoveryStore
import li.gkd.app.store.GithubUploadRecoveryRecord
import li.gkd.db.Snapshot
import li.gkd.app.util.LogUtils
import li.gkd.app.util.ZipUtils
import li.gkd.app.data.appinfo.AppInfoRepository
import li.gkd.app.util.FolderUtils
import li.gkd.app.util.ExportFileNames
import li.gkd.app.util.json
import li.gkd.app.util.keepNullJson
import li.gkd.app.util.webpLossyCompressFormat
import li.gkd.db.Db
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile

object SnapshotRepository : SnapshotStore(
    snapshotDao = Db.snapshotDao,
    snapshotRoot = FolderUtils.snapshotFolder,
    recoveryStore = GithubUploadRecoveryStore(),
)

data class SnapshotUploadArchive(
    val file: File,
    val screenshotModifiedAt: Long,
    val screenshotSha256: String,
)

internal fun snapshotUploadArchiveFileName(snapshotId: Long, capturedAt: Long?): String =
    "${ExportFileNames.timestamp(capturedAt ?: snapshotId)}-$snapshotId.zip"

// Omitting the digest reproduces the original on-disk key byte for byte.
internal fun snapshotUploadPersistenceKey(
    snapshot: Snapshot,
    screenshotModifiedAt: Long?,
    screenshotSha256: String? = null,
): String {
    val identity = buildString {
        listOf(
            "id" to snapshot.id.toString(),
            "capturedAt" to snapshot.capturedAt?.toString(),
            "appId" to snapshot.appId,
            "activityId" to snapshot.activityId,
            "screenHeight" to snapshot.screenHeight.toString(),
            "screenWidth" to snapshot.screenWidth.toString(),
            "isLandscape" to snapshot.isLandscape.toString(),
            "screenshotModifiedAt" to screenshotModifiedAt?.toString(),
        ).forEach { (name, value) ->
            append(name).append('=')
            if (value == null) append("-1:") else append(value.length).append(':').append(value)
            append(';')
        }
        if (screenshotSha256 != null) append("sha256=").append(screenshotSha256)
    }
    val digest = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
    return "snapshot:" + digest.toHexString()
}

private fun InputStream.screenshotDigest(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        digest.update(buffer, 0, count)
    }
    return digest.digest().toHexString()
}

/** Called on IO only. Match metadata first, then hash at most one file per candidate snapshot. */
internal fun matchingSnapshotRecovery(
    records: List<GithubUploadRecoveryRecord>,
    snapshot: Snapshot,
    screenshot: File,
): GithubUploadRecoveryRecord? {
    val modifiedAt = screenshot.takeIf { it.isFile }?.lastModified()
    val digest by lazy { screenshot.inputStream().use { it.screenshotDigest() } }
    val match = records.firstOrNull { record ->
        val timestamp = record.screenshotModifiedAt ?: modifiedAt
        val hash = record.screenshotSha256
        snapshotUploadPersistenceKey(snapshot, timestamp, hash) == record.persistenceKey &&
            if (hash == null) modifiedAt != null && timestamp == modifiedAt else hash == digest
    } ?: return null
    // An old key proves only the mtime. Freeze the matched bytes for a later reconciliation,
    // without changing the original key used to remove the record from disk.
    return if (match.screenshotSha256 != null) match else {
        match.copy(screenshotModifiedAt = modifiedAt, screenshotSha256 = digest)
    }
}

private const val MAX_RECENT_SNAPSHOT_IDS = 100

private val stagedDeletePattern = Regex("^\\.(\\d+)\\.delete-[0-9a-fA-F-]+$")

private fun File.stagedDeleteId(): Long? {
    val match = stagedDeletePattern.matchEntire(name) ?: return null
    val id = match.groupValues[1].toLongOrNull() ?: return null
    // A failed stat must not authorize pruning the row that keeps a staged copy recoverable.
    return id.takeIf { Files.readAttributes(toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS).isDirectory }
}

private fun File.snapshotEntries(): Array<File> =
    listFiles() ?: throw IOException("Unable to list snapshot storage")

open class SnapshotStore internal constructor(
    private val snapshotDao: Snapshot.SnapshotDao,
    snapshotRoot: File,
    private val recoveryStore: GithubUploadRecoveryStore? = null,
    private val sharedArchiveDirectory: () -> File = { FolderUtils.sharedDir },
) {
    private val mutationMutex = Mutex()
    private val fileLayout = SnapshotFileLayout(snapshotRoot)
    private val activeUploadArchives = mutableMapOf<File, Long>()

    fun snapshotFile(id: Long): File = fileLayout.committed(id).snapshotFile

    fun screenshotFile(id: Long): File = fileLayout.committed(id).screenshotFile

    fun snapshots(): Flow<List<Snapshot>> = snapshotDao.query()

    /**
     * Reconcile filesystem/Room publication windows left by process death. Run after Room opens
     * and before snapshot readers or writers start.
     */
    suspend fun recoverInterruptedMutations() = mutationMutex.withLock {
        withContext(NonCancellable + Dispatchers.IO) {
            val root = fileLayout.rootDirectory
            if (Files.notExists(root.toPath(), NOFOLLOW_LINKS)) {
                snapshotDao.queryIds().forEach { snapshotDao.deleteById(it) }
                return@withContext
            }
            val entries = root.snapshotEntries()
            val databaseIds = snapshotDao.queryIds().toMutableSet()
            val tempPattern = Regex("^\\.\\d+\\.tmp$")

            entries.forEach { entry ->
                when {
                    tempPattern.matches(entry.name) && entry.isDirectory -> entry.deleteRecursivelyRequired()
                    else -> {
                        val id = entry.stagedDeleteId() ?: return@forEach
                        val published = fileLayout.committed(id)
                        val target = published.directory
                        if (id !in databaseIds) {
                            entry.deleteRecursivelyRequired()
                        } else if (Files.notExists(target.toPath(), NOFOLLOW_LINKS)) {
                            if (!entry.renameTo(target)) {
                                throw IOException("Unable to restore snapshot directory $id")
                            }
                        } else if (published.canDiscardStagedDirectory) {
                            entry.deleteRecursivelyRequired()
                        } // Keep the staged copy if the published copy is incomplete or unreadable.
                    }
                }
            }

            databaseIds.toList().forEach { id ->
                val files = fileLayout.committed(id)
                try {
                    files.recoverInterruptedScreenshotReplacement { snapshotDao.deleteGithubAssetId(id) }
                } catch (error: IOException) {
                    LogUtils.d("暂时无法恢复快照截图", id, error::class.simpleName)
                }
                // An incomplete directory can still contain an irreplaceable screenshot or tree.
                if (Files.notExists(files.directory.toPath(), NOFOLLOW_LINKS)) {
                    snapshotDao.deleteById(id)
                    databaseIds.remove(id)
                }
            }

            root.snapshotEntries()
                .filter { it.isDirectory }
                .forEach { entry ->
                    val id = entry.name.toLongOrNull() ?: return@forEach
                    if (id !in databaseIds) entry.deleteRecursivelyRequired()
                }
        }
    }

    private fun File.deleteRecursivelyRequired() {
        if (exists() && !deleteRecursively()) {
            throw IOException("Unable to remove snapshot recovery directory $name")
        }
    }

    suspend fun markUploaded(
        snapshot: Snapshot,
        githubAssetId: Int,
        screenshotModifiedAt: Long,
        replaceExisting: Boolean = false,
        screenshotSha256: String? = null,
    ): Boolean = mutationMutex.withLock {
        withContext(Dispatchers.IO) {
            val screenshot = fileLayout.committed(snapshot.id).screenshotFile
            if (!screenshot.isFile) return@withContext false
            val matches = if (screenshotSha256 == null) {
                screenshot.lastModified() == screenshotModifiedAt
            } else {
                screenshot.inputStream().use { it.screenshotDigest() } == screenshotSha256
            }
            if (!matches) return@withContext false
            val current = snapshotDao.query().first().firstOrNull { it.id == snapshot.id }
            if (current == snapshot.copy(githubAssetId = githubAssetId)) return@withContext true
            if (current != snapshot || (!replaceExisting && snapshot.githubAssetId != null)) {
                return@withContext false
            }
            // Replace in a single write so a persistence failure leaves the previous link intact.
            snapshotDao.updateGithubAssetId(snapshot.id, githubAssetId, snapshot.githubAssetId) > 0
        }
    }

    /** Allocate an ID newer than persisted snapshots if wall time moves backward. */
    suspend fun nextSnapshotId(nowMillis: Long = System.currentTimeMillis()): Long =
        mutationMutex.withLock {
            val latestPersistedId = withContext(Dispatchers.IO) {
                snapshotDao.queryRecentIds(limit = 1).firstOrNull()
            }
            nextMonotonicSnapshotId(nowMillis, latestPersistedId)
        }

    suspend fun queryRecentSnapshotIds(maxCount: Int): List<Long> =
        snapshotDao.queryRecentIds(maxCount.coerceIn(0, MAX_RECENT_SNAPSHOT_IDS))

    suspend fun getMinSnapshot(id: Long): JsonObject = mutationMutex.withLock {
        requireNotNull(getMinSnapshotLocked(id, maxSourceBytes = null))
    }

    /** Returns null without reading when the source/cache would exceed [maxSourceBytes]. */
    suspend fun getMinSnapshot(id: Long, maxSourceBytes: Long): JsonObject? = mutationMutex.withLock {
        require(maxSourceBytes >= 0) { "maxSourceBytes must be nonnegative" }
        getMinSnapshotLocked(id, maxSourceBytes)
    }

    private suspend fun getMinSnapshotLocked(id: Long, maxSourceBytes: Long?): JsonObject? {
        val files = fileLayout.committed(id)
        val cachedText = withContext(Dispatchers.IO) {
            try {
                files.minSnapshotFile.takeIf {
                    it.isFile && it.length() > 0 && (maxSourceBytes == null || it.length() <= maxSourceBytes)
                }?.readText()
            } catch (_: IOException) {
                null // A cache read failure must not hide the source snapshot.
            }
        }
        if (cachedText != null) {
            val cachedSnapshot = withContext(Dispatchers.Default) {
                runCatching { json.decodeFromString<JsonObject>(cachedText) }.getOrNull()
            }
            if (cachedSnapshot != null) return cachedSnapshot
        }
        val text = withContext(Dispatchers.IO) {
            val source = files.snapshotFile
            if (maxSourceBytes != null && (!source.isFile || source.length() > maxSourceBytes)) {
                null
            } else {
                source.readText()
            }
        } ?: return null
        val snapshotJson = withContext(Dispatchers.Default) {
            // #1185
            json.decodeFromString<JsonObject>(text)
        }
        val minSnapshot = JsonObject(snapshotJson.toMutableMap().apply {
            this["nodes"] = JsonArray(emptyList())
        })
        withContext(Dispatchers.IO) {
            try {
                files.minSnapshotFile.writeText(keepNullJson.encodeToString(minSnapshot))
            } catch (_: IOException) {
                // A full disk or unusable cache path should not hide a successfully read snapshot.
            }
        }
        return minSnapshot
    }


    /** Delete oldest local-only snapshots until both automatic-capture limits are met.
     * The newest capture, unresolved filesystem mutations, active uploads, confirmed uploads
     * pending local recovery and already uploaded snapshots are retained even over the limits.
     */
    suspend fun pruneUnuploadedSnapshots(maxCount: Int, maxBytes: Long): List<Long> {
        require(maxCount >= 0)
        require(maxBytes >= 0)
        return mutationMutex.withLock {
            withContext(NonCancellable + Dispatchers.IO) {
                var snapshots = snapshotDao.query().first()
                var totalBytes = snapshots.sumOf {
                    fileLayout.committed(it.id).directory.recursiveLength()
                }
                if (snapshots.size <= maxCount && totalBytes <= maxBytes) return@withContext emptyList()
                // Confirmation is journaled before the active archive can release its pin.
                val pending = recoveryStore?.pendingSnapshotRecords().orEmpty()
                val deletedIds = mutableListOf<Long>()
                // IDs are monotonic, so this is the capture saved immediately before pruning.
                val newestSnapshotId = snapshots.maxOfOrNull { it.id }
                val pinnedIds = activeUploadArchives.values.toMutableSet()
                // Recovery removes staged directories once their Room row disappears. Scan once
                // under the mutation lock to protect every staged copy that recovery retained.
                val root = fileLayout.rootDirectory
                if (!Files.notExists(root.toPath(), NOFOLLOW_LINKS)) {
                    root.snapshotEntries().mapNotNullTo(pinnedIds) { it.stagedDeleteId() }
                }
                val candidates = snapshots
                    .filter { it.githubAssetId == null && it.id != newestSnapshotId && it.id !in pinnedIds }
                    .sortedBy { it.id }
                for (candidate in candidates) {
                    if (snapshots.size <= maxCount && totalBytes <= maxBytes) break
                    val current = snapshotDao.query().first().firstOrNull { it.id == candidate.id } ?: continue
                    if (current.githubAssetId != null) continue
                    val files = fileLayout.committed(current.id)
                    if (files.hasUnresolvedScreenshotReplacement) continue
                    if (pending.isNotEmpty() && matchingSnapshotRecovery(pending, current, files.screenshotFile) != null) continue
                    val directory = files.directory
                    val bytes = directory.recursiveLength()
                    val staged = stageDeletion(directory)
                    try {
                        if (snapshotDao.delete(current) != 1) {
                            throw IOException("Snapshot row changed during retention pruning")
                        }
                    } catch (e: Throwable) {
                        rollbackDeletion(directory, staged, e)
                        throw e
                    }
                    finishDeletion(staged)
                    snapshots = snapshots.filterNot { it.id == current.id }
                    totalBytes = (totalBytes - bytes).coerceAtLeast(0)
                    deletedIds += current.id
                }
                deletedIds
            }
        }
    }
    suspend fun delete(snapshot: Snapshot) {
        mutationMutex.withLock {
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable + Dispatchers.IO) {
                val directory = fileLayout.committed(snapshot.id).directory
                val staged = stageDeletion(directory)
                try {
                    snapshotDao.delete(snapshot)
                } catch (e: Throwable) {
                    rollbackDeletion(directory, staged, e)
                    throw e
                }
                finishDeletion(staged)
            }
        }
    }

    suspend fun replaceScreenshot(snapshot: Snapshot, newBytes: ByteArray): Boolean =
        mutationMutex.withLock {
            withContext(Dispatchers.IO) {
                val files = fileLayout.committed(snapshot.id)
                val oldBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(files.screenshotFile.absolutePath, oldBounds)
                if (oldBounds.outWidth <= 0 || oldBounds.outHeight <= 0) return@withContext false
                val newBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(newBytes, 0, newBytes.size, newBounds)
                if (newBounds.outWidth <= 0 || newBounds.outHeight <= 0 ||
                    oldBounds.outWidth != newBounds.outWidth || oldBounds.outHeight != newBounds.outHeight
                ) {
                    return@withContext false
                }
                val newBitmap = BitmapFactory.decodeByteArray(newBytes, 0, newBytes.size)
                    ?: return@withContext false
                val tempFile = files.directory.resolve(
                    ".${files.webpFile.name}.${System.nanoTime()}.tmp"
                )
                try {
                    FileOutputStream(tempFile).use { stream ->
                        if (!newBitmap.compress(webpLossyCompressFormat, 85, stream)) {
                            throw IOException(UiStrings.screenshot_replacement_compress_failed)
                        }
                        stream.fd.sync()
                    }
                    currentCoroutineContext().ensureActive()
                    withContext(NonCancellable) {
                        // Clear the remote asset first. A crash can then only leave a re-uploadable image.
                        snapshotDao.deleteGithubAssetId(snapshot.id)
                        // Same-directory rename replaces the original without a missing-image window.
                        Os.rename(tempFile.absolutePath, files.webpFile.absolutePath)
                        val directorySynced = try {
                            syncDirectory(files.directory)
                            true
                        } catch (error: ErrnoException) {
                            LogUtils.d("暂时无法同步快照目录", snapshot.id, error.errno)
                            false
                        }
                        if (directorySynced && files.legacyPngFile.exists() && !files.legacyPngFile.delete()) {
                            LogUtils.d("无法删除旧快照截图", files.legacyPngFile.absolutePath)
                        }
                    }
                    true
                } finally {
                    newBitmap.recycle()
                    tempFile.delete()
                }
            }
        }

    suspend fun createUploadArchive(snapshotId: Long): SnapshotUploadArchive =
        mutationMutex.withLock {
            var createdFile: File? = null
            try {
                val archive = withContext(Dispatchers.IO) {
                    val capturedAt = snapshotDao.queryCapturedAt(snapshotId)
                    val screenshot = fileLayout.committed(snapshotId).screenshotFile
                    val screenshotModifiedAt = screenshot.lastModified()
                    val file = createArchiveLocked(snapshotId, capturedAt = capturedAt)
                    // Keep the file reachable if cancellation wins while returning to the caller.
                    createdFile = file
                    // Bind recovery to the bytes actually sent, even if the local file changes later.
                    val digest = ZipFile(file).use { zip ->
                        val image = zip.getEntry(screenshot.name) ?: throw IOException("Missing archived screenshot")
                        zip.getInputStream(image).use { it.screenshotDigest() }
                    }
                    SnapshotUploadArchive(file, screenshotModifiedAt, digest)
                }
                activeUploadArchives[archive.file] = snapshotId
                archive
            } catch (failure: Throwable) {
                createdFile?.let { file ->
                    try {
                        deleteArchive(file)
                    } catch (cleanupFailure: Exception) {
                        if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
                    }
                }
                throw failure
            }
        }

    suspend fun createArchive(
        snapshotId: Long,
        appId: String? = null,
        activityId: String? = null,
        capturedAt: Long? = null,
    ): File =
        mutationMutex.withLock {
            createArchiveLocked(snapshotId, appId, activityId, capturedAt)
        }

    private suspend fun createArchiveLocked(
        snapshotId: Long,
        appId: String? = null,
        activityId: String? = null,
        capturedAt: Long? = null,
    ): File =
        withContext(Dispatchers.IO) {
            val sharedDir = sharedArchiveDirectory()
            val filename = if (appId != null) {
                val appName = AppInfoRepository.appInfoMapFlow.value[appId]?.name
                    ?.filterNot { char -> char in "\\/:*?\"<>|" || char <= ' ' }
                val stem = if (activityId != null) {
                    "${(appName ?: appId).take(20)}_${
                        activityId.split('.').last().take(40)
                    }-${ExportFileNames.timestamp(capturedAt ?: snapshotId)}"
                } else {
                    "${(appName ?: appId).take(20)}-${ExportFileNames.timestamp(capturedAt ?: snapshotId)}"
                }
                ExportFileNames.availableName(stem, "zip") { name ->
                    sharedDir.listFiles().orEmpty().any { directory ->
                        directory.isDirectory && directory.name.startsWith("snapshot-") &&
                            directory.resolve(name).exists()
                    }
                }
            } else {
                snapshotUploadArchiveFileName(snapshotId, capturedAt)
            }
            require(File(filename).name == filename) { UiStrings.archive_name_invalid }
            val outputDirectory = sharedDir.resolve(
                "snapshot-$snapshotId-${UUID.randomUUID()}"
            )
            if (!outputDirectory.mkdirs()) {
                throw IOException(UiStrings.snapshot_archive_directory_create_failed)
            }
            val outputFile = outputDirectory.resolve(filename)
            try {
                val files = fileLayout.committed(snapshotId)
                if (!files.hasCompleteFiles) {
                    throw IOException(UiStrings.snapshot_files_incomplete(snapshotId))
                }
                if (!ZipUtils.zipFiles(
                        listOf(files.snapshotFile, files.screenshotFile),
                        outputFile,
                    )
                ) {
                    throw IOException(UiStrings.snapshot_compress_failed)
                }
                outputFile
            } catch (e: Throwable) {
                if (!outputDirectory.deleteRecursively()) {
                    e.addSuppressed(IOException(UiStrings.snapshot_archive_directory_cleanup_failed))
                }
                throw e
            }
        }

    suspend fun deleteArchive(file: File) = withContext(NonCancellable + Dispatchers.IO) {
        val directory = file.parentFile ?: return@withContext
        if (directory.parentFile != sharedArchiveDirectory() || !directory.name.startsWith("snapshot-")) {
            return@withContext
        }
        if (directory.exists() && !directory.deleteRecursively()) {
            LogUtils.d("无法清理快照压缩目录", directory.absolutePath)
        }
    }

    suspend fun releaseUploadArchive(file: File) = withContext(NonCancellable) {
        try {
            deleteArchive(file)
        } finally {
            mutationMutex.withLock { activeUploadArchives.remove(file) }
        }
    }

    suspend fun save(snapshot: ComplexSnapshot, bitmap: Bitmap): Unit = mutationMutex.withLock {
        withContext(Dispatchers.IO) {
            commitSnapshotDirectory(
                layout = fileLayout,
                id = snapshot.id,
                write = { files ->
                    files.webpFile.outputStream().use { stream ->
                        if (!bitmap.compress(webpLossyCompressFormat, 85, stream)) {
                            throw IOException(UiStrings.snapshot_screenshot_compress_failed)
                        }
                    }
                    files.snapshotFile.writeText(
                        keepNullJson.encodeToString(snapshot)
                    )
                    files.minSnapshotFile.writeText(
                        keepNullJson.encodeToString(snapshot.copy(nodes = emptyList()))
                    )
                },
                publish = {
                    snapshotDao.insert(snapshot.toSnapshot())
                },
                syncDirectory = ::syncDirectory,
            )
        }
    }

    private fun stageDeletion(target: File): File? {
        if (!target.exists()) return null
        val staged = requireNotNull(target.parentFile)
            .resolve(".${target.name}.delete-${UUID.randomUUID()}")
        if (!target.renameTo(staged)) {
            throw IOException(UiStrings.directory_stage_delete_failed(target.name))
        }
        return staged
    }

    private fun rollbackDeletion(target: File, staged: File?, cause: Throwable) {
        if (staged == null) return
        if (target.exists() && !target.deleteRecursively()) {
            cause.addSuppressed(IOException(UiStrings.directory_rollback_cleanup_failed(target.name)))
            return
        }
        if (!staged.renameTo(target)) {
            cause.addSuppressed(IOException(UiStrings.snapshot_directory_restore_failed(target.name)))
        }
    }

    private fun finishDeletion(staged: File?) {
        if (staged != null && staged.exists() && !staged.deleteRecursively()) {
            LogUtils.d("无法清理已删除快照目录", staged.absolutePath)
        }
    }

    private fun File.recursiveLength(): Long {
        if (Files.isSymbolicLink(toPath())) return 0
        if (isFile) return length().coerceAtLeast(0)
        if (!isDirectory) return 0
        val children = listFiles() ?: throw IOException("Unable to list snapshot files")
        return children.sumOf { it.recursiveLength() }
    }

    private fun syncDirectory(directory: File) {
        val descriptor = Os.open(directory.absolutePath, OsConstants.O_RDONLY, 0)
        try {
            Os.fsync(descriptor)
        } finally {
            Os.close(descriptor)
        }
    }

}
