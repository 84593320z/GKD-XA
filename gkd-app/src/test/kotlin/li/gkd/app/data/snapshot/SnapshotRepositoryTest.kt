package li.gkd.app.data.snapshot

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import li.gkd.app.data.GithubPoliciesAsset
import li.gkd.app.feature.snapshot.createSnapshotUploadItem
import li.gkd.app.store.GithubUploadRecoveryRecord
import li.gkd.app.store.GithubUploadRecoveryStore
import li.gkd.app.ui.component.GithubUploadState
import li.gkd.app.ui.component.GithubUploadStatus
import li.gkd.app.util.ExportFileNames
import li.gkd.app.util.IMPORT_SHORT_URL
import li.gkd.db.Snapshot
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64

class SnapshotRepositoryTest {
    @Test
    fun uploadArchiveFileNameUsesCapturedTimeAndRetainsSnapshotId() {
        val snapshotId = 1_790_229_600_000L
        val capturedAt = 1_790_143_200_000L

        assertEquals(
            "${ExportFileNames.timestamp(capturedAt)}-$snapshotId.zip",
            snapshotUploadArchiveFileName(snapshotId, capturedAt),
        )
        assertEquals(
            "${ExportFileNames.timestamp(snapshotId)}-$snapshotId.zip",
            snapshotUploadArchiveFileName(snapshotId, null),
        )
    }
    @Test
    fun backwardsWallClockStillAllocatesNewerIdAndPrunesOldestFirst() = runBlocking {
        val root = Files.createTempDirectory("gkd-snapshot-monotonic-id").toFile()
        try {
            val rows = mutableListOf(snapshot(1_000L), snapshot(1_001L))
            val dao = FakeSnapshotDao(
                snapshotIds = mutableSetOf(1_000L, 1_001L),
                rows = rows,
            )
            val repository = SnapshotStore(dao, root)
            completeSnapshotDirectory(root.resolve(1_000L.toString()), 1_000L)
            completeSnapshotDirectory(root.resolve(1_001L.toString()), 1_001L)

            val newId = repository.nextSnapshotId(nowMillis = 500L)
            assertEquals(1_002L, newId)
            rows += snapshot(newId)
            dao.snapshotIds += newId
            completeSnapshotDirectory(root.resolve(newId.toString()), newId)

            assertEquals(
                listOf(1_000L),
                repository.pruneUnuploadedSnapshots(maxCount = 2, maxBytes = Long.MAX_VALUE),
            )
            assertEquals(setOf(1_001L, 1_002L), dao.snapshotIds)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun uploadLinkIsRecordedWhenScreenshotIsUnchanged() = runBlocking {
        val root = Files.createTempDirectory("gkd-snapshot-upload-test").toFile()
        try {
            val screenshot = screenshot(root)
            val snapshot = snapshot(1)
            val dao = FakeSnapshotDao(rows = mutableListOf(snapshot))
            val repository = SnapshotStore(dao, root)

            assertTrue(repository.markUploaded(snapshot, 42, screenshot.lastModified()))
            assertTrue(repository.markUploaded(snapshot, 42, screenshot.lastModified()))
            assertEquals(42, dao.markedAssetId)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun reuploadReplacesLinkOnlyForUnchangedScreenshot() = runBlocking {
        val root = Files.createTempDirectory("gkd-snapshot-reupload-test").toFile()
        try {
            val screenshot = screenshot(root)
            val snapshot = snapshot(1)
            val dao = FakeSnapshotDao(rows = mutableListOf(snapshot))
            val repository = SnapshotStore(dao, root)
            val modifiedAt = screenshot.lastModified()
            assertTrue(repository.markUploaded(snapshot, 42, modifiedAt))

            val uploaded = snapshot.copy(githubAssetId = 42)
            assertFalse(repository.markUploaded(uploaded, 43, modifiedAt))
            assertFalse(repository.markUploaded(uploaded, 43, modifiedAt + 1, replaceExisting = true))
            assertFalse(repository.markUploaded(snapshot, 43, modifiedAt, replaceExisting = true))
            assertEquals(42, dao.markedAssetId)

            assertTrue(repository.markUploaded(uploaded, 43, modifiedAt, replaceExisting = true))
            assertFalse(repository.markUploaded(uploaded, 44, modifiedAt, replaceExisting = true))
            assertEquals(43, dao.markedAssetId)
            assertTrue(dao.invalidatedUploads.isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun uploadLinkIsNotRecordedAfterScreenshotChanges() = runBlocking {
        val root = Files.createTempDirectory("gkd-snapshot-upload-changed-test").toFile()
        try {
            val screenshot = screenshot(root)
            val originalModifiedAt = screenshot.lastModified()
            assertTrue(screenshot.setLastModified(originalModifiedAt + 10_000))
            val snapshot = snapshot(1)
            val dao = FakeSnapshotDao(rows = mutableListOf(snapshot))
            val repository = SnapshotStore(dao, root)

            assertFalse(repository.markUploaded(snapshot, 42, originalModifiedAt))
            assertEquals(null, dao.markedAssetId)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun pruneDeletesOldestUnuploadedBeforeUploadedSnapshots() = runBlocking {
        val root = Files.createTempDirectory("gkd-snapshot-retention-count").toFile()
        try {
            val rows = mutableListOf(
                snapshot(1).copy(githubAssetId = 101),
                snapshot(2),
                snapshot(3),
            )
            rows.forEach { writeSnapshotStorage(root, it.id, 1) }
            val dao = FakeSnapshotDao(
                snapshotIds = rows.mapTo(mutableSetOf()) { it.id },
                rows = rows,
            )
            val repository = SnapshotStore(dao, root)

            assertEquals(listOf(2L), repository.pruneUnuploadedSnapshots(maxCount = 2, maxBytes = Long.MAX_VALUE))
            assertEquals(setOf(1L, 3L), dao.snapshotIds)
            assertTrue(root.resolve("1").isDirectory)
            assertFalse(root.resolve("2").exists())
            assertTrue(root.resolve("3").isDirectory)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun pruneSkipsSnapshotUntilAllUploadArchivesAreReleased() = runBlocking {
        val directory = Files.createTempDirectory("gkd-snapshot-retention-upload-pin").toFile()
        try {
            val root = directory.resolve("snapshots").apply { check(mkdir()) }
            val archiveRoot = directory.resolve("shared").apply { check(mkdir()) }
            val rows = mutableListOf(snapshot(1), snapshot(2), snapshot(3))
            rows.forEach { writeSnapshotStorage(root, it.id, 1) }
            screenshot(root)
            val dao = FakeSnapshotDao(
                snapshotIds = rows.mapTo(mutableSetOf()) { it.id },
                rows = rows,
            )
            val repository = SnapshotStore(dao, root) { archiveRoot }
            val first = repository.createUploadArchive(1).file
            val second = repository.createUploadArchive(1).file
            assertTrue(first.isFile)
            assertTrue(second.isFile)

            assertEquals(listOf(2L), repository.pruneUnuploadedSnapshots(maxCount = 2, maxBytes = Long.MAX_VALUE))
            repository.releaseUploadArchive(first)
            assertFalse(first.exists())
            assertTrue(second.isFile)
            assertEquals(emptyList<Long>(), repository.pruneUnuploadedSnapshots(maxCount = 1, maxBytes = Long.MAX_VALUE))
            assertEquals(setOf(1L, 3L), dao.snapshotIds)

            repository.releaseUploadArchive(second)
            assertFalse(second.exists())
            assertEquals(listOf(1L), repository.pruneUnuploadedSnapshots(maxCount = 1, maxBytes = Long.MAX_VALUE))
            assertEquals(setOf(3L), dao.snapshotIds)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun confirmedUploadSurvivesMtimeChangeRestartAndPruningBeforeLocalSave() = runBlocking {
        val directory = Files.createTempDirectory("gkd-snapshot-retention-recovery").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val root = directory.resolve("snapshots").apply { check(mkdir()) }
            val archiveRoot = directory.resolve("shared").apply { check(mkdir()) }
            val journalFile = directory.resolve("github_upload_recovery.json")
            val pending = snapshot(1)
            val rows = mutableListOf(pending, snapshot(2), snapshot(3))
            rows.forEach { writeSnapshotStorage(root, it.id, 1) }
            val image = screenshot(root)
            val snapshotIds = rows.mapTo(mutableSetOf()) { it.id }

            fun store(failure: IOException? = null) = SnapshotStore(
                FakeSnapshotDao(snapshotIds = snapshotIds, rows = rows, updateGithubAssetFailure = failure),
                root, recoveryStore = GithubUploadRecoveryStore(journalFile) {},
                sharedArchiveDirectory = { archiveRoot },
            )
            fun item(repository: SnapshotStore) = createSnapshotUploadItem(
                snapshot = pending, label = "example", replaceExisting = false,
                screenshot = { repository.screenshotFile(pending.id) },
                buildArchive = { repository.createUploadArchive(pending.id) },
                releaseArchive = repository::releaseUploadArchive,
                markUploaded = repository::markUploaded,
            )
            var uploads = 0
            val asset = GithubPoliciesAsset(42, "https://github.com/user-attachments/files/42/file.zip")
            fun state() = GithubUploadState(
                scope = scope, onOpenCookieHelp = {}, cookieFlowOverride = MutableStateFlow("cookie"),
                recoveryStore = GithubUploadRecoveryStore(journalFile) {},
                fileUploader = { _, _, _, confirm ->
                    uploads++
                    check(image.setLastModified(30_000)) // Changed again after building the ZIP.
                    confirm(asset)
                    asset
                },
            )
            suspend fun GithubUploadState.finished() = withTimeout(5_000) {
                statusFlow.filterIsInstance<GithubUploadStatus.Finished>().first { !it.reconciliationInProgress }
            }
            val queued = item(store(IOException("Room unavailable")))
            assertTrue(image.setLastModified(20_000)) // The queued version must not be journaled.
            val first = state()
            assertTrue(first.startTask(queued))
            assertEquals(1, first.finished().persistenceFailures.size)
            assertTrue(archiveRoot.listFiles()!!.isEmpty())
            assertEquals(null, rows.first().githubAssetId)
            val reopenedJournal = GithubUploadRecoveryStore(journalFile) {}
            val confirmed = reopenedJournal.load().single()
            val digest = MessageDigest.getInstance("SHA-256").digest(image.readBytes()).toHexString()
            assertEquals(20_000L, confirmed.screenshotModifiedAt)
            assertEquals(digest, confirmed.screenshotSha256)
            assertEquals(snapshotUploadPersistenceKey(pending, 20_000, digest), confirmed.persistenceKey)
            assertEquals(IMPORT_SHORT_URL + asset.id, confirmed.link)
            assertTrue(image.setLastModified(40_000))
            val reopenedStore = store()
            assertEquals(listOf(2L), reopenedStore.pruneUnuploadedSnapshots(1, 1L))
            assertEquals(setOf(1L, 3L), snapshotIds)
            assertTrue(image.isFile)

            val reopened = state()
            assertTrue(reopened.startTask(item(reopenedStore)))
            val failure = reopened.finished().persistenceFailures.single()
            assertEquals(confirmed.link, failure.link)
            reopened.reconcilePersistenceFailure(failure)
            assertTrue(reopened.finished().persistenceFailures.isEmpty())
            assertEquals(1, uploads)
            assertFalse(journalFile.exists())
            assertEquals(asset.id, rows.first { it.id == pending.id }.githubAssetId)
            assertEquals(emptyList<Long>(), reopenedStore.pruneUnuploadedSnapshots(1, 1L))
        } finally {
            scope.cancel()
            directory.deleteRecursively()
        }
    }

    @Test
    fun differentImageWithSameTimestampCannotRecoverOrPinPriorUpload() = runBlocking {
        val directory = Files.createTempDirectory("gkd-snapshot-prune-replaced").toFile()
        try {
            val root = directory.resolve("snapshots")
            val journal = GithubUploadRecoveryStore(directory.resolve("journal.json")) {}
            val pending = snapshot(1)
            val rows = mutableListOf(pending, snapshot(2))
            rows.forEach { writeSnapshotStorage(root, it.id, 1) }
            val image = screenshot(root)
            val store = SnapshotStore(
                FakeSnapshotDao(snapshotIds = mutableSetOf(1, 2), rows = rows), root, journal,
            ) { directory.resolve("shared") }
            val archive = store.createUploadArchive(1)
            val timestamp = archive.screenshotModifiedAt
            val digest = archive.screenshotSha256
            val key = snapshotUploadPersistenceKey(pending, timestamp, digest)
            val record = GithubUploadRecoveryRecord(key, IMPORT_SHORT_URL + 42, null, timestamp, digest)
            journal.put(record)
            store.releaseUploadArchive(archive.file)
            image.writeBytes(completeWebp())
            assertTrue(image.setLastModified(timestamp))
            assertEquals(null, matchingSnapshotRecovery(journal.load(), pending, image))
            assertFalse(store.markUploaded(pending, 42, timestamp, screenshotSha256 = digest))
            assertEquals(listOf(1L), store.pruneUnuploadedSnapshots(1, 1L))
            assertEquals(listOf(record), journal.load())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun legacyRecoveryKeyPinsOnlyItsOriginalVersionAndUnreadableJournalAbortsPruning() = runBlocking {
        val directory = Files.createTempDirectory("gkd-snapshot-prune-legacy").toFile()
        try {
            val root = directory.resolve("snapshots")
            val journalFile = directory.resolve("journal.json")
            val journal = GithubUploadRecoveryStore(journalFile) {}
            val pending = snapshot(1)
            val rows = mutableListOf(pending, snapshot(2))
            rows.forEach { writeSnapshotStorage(root, it.id, 1) }
            val image = screenshot(root)
            val store = SnapshotStore(FakeSnapshotDao(snapshotIds = mutableSetOf(1, 2), rows = rows), root, journal)
            val key = snapshotUploadPersistenceKey(pending, image.lastModified())
            journalFile.writeText("""[{"persistenceKey":"$key","link":"${IMPORT_SHORT_URL}42"}]""")
            assertTrue(store.pruneUnuploadedSnapshots(1, 1L).isEmpty())
            assertTrue(image.setLastModified(50_000))
            assertEquals(null, matchingSnapshotRecovery(journal.load(), pending, image))
            journalFile.writeText("invalid")
            assertTrue(runCatching { store.pruneUnuploadedSnapshots(1, 1L) }.exceptionOrNull() is IOException)
            assertTrue(image.exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun pruneEnforcesByteLimitWithoutDeletingUploadedSnapshots() = runBlocking {
        val root = Files.createTempDirectory("gkd-snapshot-retention-bytes").toFile()
        try {
            val rows = mutableListOf(
                snapshot(1).copy(githubAssetId = 101),
                snapshot(2),
                snapshot(3),
            )
            writeSnapshotStorage(root, 1, 4)
            writeSnapshotStorage(root, 2, 3)
            writeSnapshotStorage(root, 3, 2)
            val dao = FakeSnapshotDao(
                snapshotIds = rows.mapTo(mutableSetOf()) { it.id },
                rows = rows,
            )
            val repository = SnapshotStore(dao, root)

            assertEquals(listOf(2L), repository.pruneUnuploadedSnapshots(maxCount = 50, maxBytes = 6))
            assertEquals(setOf(1L, 3L), dao.snapshotIds)
            assertEquals(6L, dao.snapshotIds.sumOf { id ->
                root.resolve(id.toString()).listFiles().orEmpty().sumOf { it.length() }
            })
            assertTrue(root.resolve("1").isDirectory)
            assertFalse(root.resolve("2").exists())
            assertTrue(root.resolve("3").isDirectory)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun pruneKeepsNewestCaptureWhenUploadedSnapshotsAloneExceedBothLimits() = runBlocking {
        val root = Files.createTempDirectory("gkd-snapshot-retention-soft-cap").toFile()
        try {
            val rows = mutableListOf(
                snapshot(1).copy(githubAssetId = 101),
                snapshot(2).copy(githubAssetId = 102),
                snapshot(3),
                snapshot(4),
            )
            writeSnapshotStorage(root, 1, 4)
            writeSnapshotStorage(root, 2, 4)
            writeSnapshotStorage(root, 3, 2)
            writeSnapshotStorage(root, 4, 2)
            val dao = FakeSnapshotDao(
                snapshotIds = rows.mapTo(mutableSetOf()) { it.id },
                rows = rows,
            )
            val repository = SnapshotStore(dao, root)
            val maxCount = 1
            val maxBytes = 7L
            val uploadedIds = setOf(1L, 2L)

            assertTrue(uploadedIds.size > maxCount)
            assertTrue(uploadedIds.sumOf { id ->
                root.resolve(id.toString()).listFiles().orEmpty().sumOf { it.length() }
            } > maxBytes)
            assertEquals(listOf(3L), repository.pruneUnuploadedSnapshots(maxCount, maxBytes))
            assertEquals(setOf(1L, 2L, 4L), dao.snapshotIds)
            assertFalse(root.resolve("3").exists())
            assertTrue(root.resolve("4").isDirectory)
            assertTrue(dao.snapshotIds.size > maxCount)
            assertTrue(dao.snapshotIds.sumOf { id ->
                root.resolve(id.toString()).listFiles().orEmpty().sumOf { it.length() }
            } > maxBytes)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun writeSnapshotStorage(root: java.io.File, id: Long, byteCount: Int) {
        val directory = root.resolve(id.toString()).apply { check(mkdirs()) }
        directory.resolve("$id.json").writeBytes(ByteArray(byteCount) { 0x41 })
    }
    private fun screenshot(root: java.io.File) = root.resolve("1").apply { mkdirs() }
        .resolve("1.png").apply {
            writeBytes(completePng())
            check(setLastModified(10_000))
        }

    @Test
    fun recentSnapshotIdQueryNeverReturnsMoreThanOneHundred() = runBlocking {
        val root = Files.createTempDirectory("gkd-snapshot-id-budget").toFile()
        try {
            val ids = (1L..150L).toMutableSet()
            val repository = SnapshotStore(FakeSnapshotDao(snapshotIds = ids), root)

            val result = repository.queryRecentSnapshotIds(1_000)

            assertEquals(100, result.size)
            assertEquals((150L downTo 51L).toList(), result)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun oversizedSnapshotIsRejectedBeforeReadingTheFullJson() = runBlocking {
        val root = Files.createTempDirectory("gkd-snapshot-byte-budget").toFile()
        try {
            val directory = root.resolve("1").apply { mkdirs() }
            directory.resolve("1.json").writeText("{\"payload\":\"" + "x".repeat(4_096) + "\"}")
            val repository = SnapshotStore(FakeSnapshotDao(), root)

            assertEquals(null, repository.getMinSnapshot(1, maxSourceBytes = 128))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun recoveryClearsRowsWhenSnapshotRootIsConfirmedAbsent() = runBlocking {
        val root = Files.createTempDirectory("gkd-snapshot-missing-root").toFile()
        val dao = FakeSnapshotDao(snapshotIds = mutableSetOf(1, 2))
        try {
            assertTrue(root.delete())

            SnapshotStore(dao, root).recoverInterruptedMutations()

            assertTrue(dao.snapshotIds.isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun recoveryRestoresStagedDeleteWhenRoomRowStillExists() = runBlocking {
        val root = Files.createTempDirectory("gkd-snapshot-recover-delete-rollback").toFile()
        val staged = root.resolve(".1.delete-01234567-abcd-1234-abcd-0123456789ab")
        try {
            completeSnapshotDirectory(staged, 1)
            val dao = FakeSnapshotDao(snapshotIds = mutableSetOf(1))
            val repository = SnapshotStore(dao, root)

            repository.recoverInterruptedMutations()

            assertTrue(root.resolve("1/1.json").isFile)
            assertTrue(root.resolve("1/1.png").isFile)
            assertFalse(staged.exists())
            assertEquals(setOf(1L), dao.snapshotIds)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun recoveryFinishesDeleteWhenRoomRowWasAlreadyRemoved() = runBlocking {
        val root = Files.createTempDirectory("gkd-snapshot-recover-delete-commit").toFile()
        val staged = root.resolve(".1.delete-01234567-abcd-1234-abcd-0123456789ab")
        try {
            completeSnapshotDirectory(staged, 1)
            val repository = SnapshotStore(FakeSnapshotDao(snapshotIds = mutableSetOf()), root)

            repository.recoverInterruptedMutations()

            assertFalse(staged.exists())
            assertTrue(root.listFiles().orEmpty().isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun recoveryRemovesOrphanPublishedAndTemporaryDirsAndDanglingRows() = runBlocking {
        val root = Files.createTempDirectory("gkd-snapshot-recover-mismatch").toFile()
        try {
            completeSnapshotDirectory(root.resolve("2"), 2)
            root.resolve(".3.tmp").apply { mkdirs(); resolve("partial").writeText("partial") }
            val dao = FakeSnapshotDao(snapshotIds = mutableSetOf(1, 3))
            val repository = SnapshotStore(dao, root)

            repository.recoverInterruptedMutations()

            assertTrue(root.listFiles().orEmpty().isEmpty())
            assertTrue(dao.snapshotIds.isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun recoveryRetainsUndecidableBackupsAndInvalidatesPotentiallyStaleUpload() = runBlocking {
        val root = Files.createTempDirectory("gkd-snapshot-recover-screenshot").toFile()
        try {
            val directory = root.resolve("1").apply { mkdirs() }
            directory.resolve("1.json").writeText("{}")
            val original = directory.resolve(".1.webp.replace-01234567-abcd-1234-abcd-0123456789ab")
            original.writeBytes(completeWebp())
            val uncertain = directory.resolve("1.webp").apply { mkdir() }
            val pending = directory.resolve(".1.webp.123.tmp").apply { writeBytes(completeWebp()) }
            val dao = FakeSnapshotDao(snapshotIds = mutableSetOf(1))
            val repository = SnapshotStore(dao, root)

            repeat(2) { repository.recoverInterruptedMutations() }

            assertTrue(uncertain.isDirectory)
            assertArrayEquals(completeWebp(), original.readBytes())
            assertArrayEquals(completeWebp(), pending.readBytes())
            assertEquals(listOf(1L, 1L), dao.invalidatedUploads)
            assertEquals(setOf(1L), dao.snapshotIds)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun prunePreservesUnresolvedReplacementAfterRecoveryButExplicitDeleteStillWorks() = runBlocking {
        val root = Files.createTempDirectory("gkd-snapshot-prune-recovery").toFile()
        try {
            val rows = mutableListOf(snapshot(1).copy(githubAssetId = 42), snapshot(2), snapshot(3))
            val dao = FakeSnapshotDao(snapshotIds = rows.mapTo(mutableSetOf()) { it.id }, rows = rows)
            val repository = SnapshotStore(dao, root)
            val directory = root.resolve("1").apply { check(mkdir()) }
            directory.resolve("1.json").writeText("""{"id":1,"nodes":[]}""")
            val header = "RIFF\u0004\u0000\u0000\u0000WEBP".encodeToByteArray()
            directory.resolve("1.webp").writeBytes(header)
            val backup = directory.resolve(".1.webp.replace-01234567-abcd-1234-abcd-0123456789ab")
            backup.writeBytes(completeWebp())
            completeSnapshotDirectory(root.resolve("2"), 2)
            completeSnapshotDirectory(root.resolve("3"), 3)
            // An unrelated file with another snapshot's ID must not pin this candidate.
            root.resolve("2").resolve(backup.name).writeBytes(completeWebp())

            // Plain JVM Android stubs cannot decode the original, so recovery must defer it.
            repository.recoverInterruptedMutations()
            assertEquals(null, rows.first { it.id == 1L }.githubAssetId)
            assertArrayEquals(header, directory.resolve("1.webp").readBytes())
            assertArrayEquals(completeWebp(), backup.readBytes())

            assertEquals(listOf(2L), repository.pruneUnuploadedSnapshots(maxCount = 1, maxBytes = 1L))
            assertEquals(setOf(1L, 3L), dao.snapshotIds)
            assertArrayEquals(completeWebp(), backup.readBytes())
            assertTrue(repository.pruneUnuploadedSnapshots(maxCount = 1, maxBytes = 1L).isEmpty())

            val reopened = SnapshotStore(dao, root)
            reopened.recoverInterruptedMutations()
            assertArrayEquals(completeWebp(), backup.readBytes())
            reopened.delete(snapshot(1))
            assertFalse(directory.exists())
            assertEquals(setOf(3L), dao.snapshotIds)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun pruneKeepsOnlyCompleteImageInTempAcrossRestartUntilExplicitDelete() = runBlocking {
        val root = Files.createTempDirectory("gkd-snapshot-prune-temp").toFile()
        try {
            val rows = mutableListOf(snapshot(1), snapshot(2), snapshot(3), snapshot(4))
            val dao = FakeSnapshotDao(snapshotIds = rows.mapTo(mutableSetOf()) { it.id }, rows = rows)
            val repository = SnapshotStore(dao, root)
            // One missing publication and one truncated publication, neither with a replace backup.
            writeSnapshotStorage(root, 1, 1)
            writeSnapshotStorage(root, 2, 1)
            root.resolve("2/2.webp").writeBytes(completeWebp().copyOf(12))
            val temps = listOf(root.resolve("1/.1.webp.123.tmp"), root.resolve("2/.2.webp.-456.tmp"))
            temps.forEach { it.writeBytes(completeWebp()) }
            completeSnapshotDirectory(root.resolve("3"), 3)
            completeSnapshotDirectory(root.resolve("4"), 4)
            root.resolve("3/.1.webp.123.tmp").writeBytes(completeWebp())
            root.resolve("3/.3.webp.other.tmp").writeBytes(completeWebp())
            assertTrue(root.resolve("3/.3.webp.123.tmp").mkdir())

            repository.recoverInterruptedMutations()
            temps.forEach { assertArrayEquals(completeWebp(), it.readBytes()) }
            assertEquals(listOf(3L), repository.pruneUnuploadedSnapshots(maxCount = 1, maxBytes = 1L))

            val reopened = SnapshotStore(dao, root)
            reopened.recoverInterruptedMutations()
            assertEquals(setOf(1L, 2L, 4L), dao.snapshotIds)
            assertTrue(dao.invalidatedUploads.isEmpty())
            temps.forEach { assertArrayEquals(completeWebp(), it.readBytes()) }
            reopened.delete(snapshot(1))
            reopened.delete(snapshot(2))
            assertEquals(setOf(4L), dao.snapshotIds)
            temps.forEach { assertFalse(it.exists()) }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun recoveryRetainsIncompleteSnapshotDataForExistingRow() = runBlocking {
        val root = Files.createTempDirectory("gkd-snapshot-preserve-incomplete").toFile()
        try {
            val directory = root.resolve("1").apply { mkdirs() }
            val source = directory.resolve("1.json").apply { writeText("{}") }
            val dao = FakeSnapshotDao(snapshotIds = mutableSetOf(1))

            SnapshotStore(dao, root).recoverInterruptedMutations()

            assertTrue(source.isFile)
            assertEquals(setOf(1L), dao.snapshotIds)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun recoveryAndPruneKeepStagedCopyAcrossRestartUntilExplicitDelete() = runBlocking {
        val root = Files.createTempDirectory("gkd-snapshot-keep-staged").toFile()
        try {
            val staged = root.resolve(".1.delete-aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
            completeSnapshotDirectory(staged, 1)
            val published = root.resolve("1").apply { mkdirs() }
            val source = published.resolve("1.json").apply { writeText("{}") }
            published.resolve("1.webp").writeBytes(completeWebp().copyOf(12))
            completeSnapshotDirectory(root.resolve("2"), 2)
            completeSnapshotDirectory(root.resolve("3"), 3)
            // Neither a regular file nor a directory with a trailing suffix is a staged deletion.
            val unrelatedFile = root.resolve(".2.delete-aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
            unrelatedFile.writeText("unrelated")
            val unrelatedDir = root.resolve("${unrelatedFile.name}.other").apply { check(mkdir()) }
            val rows = mutableListOf(snapshot(1), snapshot(2), snapshot(3))
            val dao = FakeSnapshotDao(snapshotIds = rows.mapTo(mutableSetOf()) { it.id }, rows = rows)
            val repository = SnapshotStore(dao, root)

            repository.recoverInterruptedMutations()
            assertArrayEquals(completePng(), staged.resolve("1.png").readBytes())
            assertEquals(listOf(2L), repository.pruneUnuploadedSnapshots(maxCount = 1, maxBytes = 1L))

            val reopened = SnapshotStore(dao, root)
            reopened.recoverInterruptedMutations()
            assertTrue(staged.resolve("1.json").isFile)
            assertArrayEquals(completePng(), staged.resolve("1.png").readBytes())
            assertTrue(source.isFile)
            assertEquals(setOf(1L, 3L), dao.snapshotIds)
            assertTrue(reopened.pruneUnuploadedSnapshots(maxCount = 1, maxBytes = 1L).isEmpty())

            reopened.delete(snapshot(1))
            assertEquals(setOf(3L), dao.snapshotIds)
            assertFalse(published.exists())
            SnapshotStore(dao, root).recoverInterruptedMutations()
            assertFalse(staged.exists())
            assertTrue(unrelatedFile.isFile)
            assertTrue(unrelatedDir.isDirectory)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun boundedSummaryUsesSourceWhenCacheCannotBeWritten() = runBlocking {
        val root = Files.createTempDirectory("gkd-snapshot-cache-unavailable").toFile()
        try {
            val directory = root.resolve("1").apply { mkdirs() }
            directory.resolve("1.json").writeText("""{"id":1,"nodes":[{}]}""")
            assertTrue(directory.resolve("1.min.json").mkdirs())

            val summary = SnapshotStore(FakeSnapshotDao(), root).getMinSnapshot(1, 128)

            assertEquals("""{"id":1,"nodes":[]}""", summary.toString())
        } finally {
            root.deleteRecursively()
        }
    }

    private fun completeSnapshotDirectory(directory: java.io.File, id: Long) {
        check(directory.mkdirs())
        directory.resolve("$id.json").writeText("{}")
        directory.resolve("$id.png").writeBytes(completePng())
    }

    @Test
    fun deleteRestoresDirectoryWhenDatabaseDeleteFails() = runBlocking {
        val root = Files.createTempDirectory("gkd-snapshot-delete-test").toFile()
        val snapshot = snapshot()
        val directory = root.resolve(snapshot.id.toString()).apply { mkdirs() }
        directory.resolve("data").writeText("value")
        try {
            val repository = SnapshotStore(FakeSnapshotDao(deleteFailure = IOException("db")), root)

            val result = runCatching { repository.delete(snapshot) }

            assertTrue(result.isFailure)
            assertTrue(directory.resolve("data").isFile)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun deleteRemovesStagedDirectoryAfterDatabaseDeleteSucceeds() = runBlocking {
        val root = Files.createTempDirectory("gkd-snapshot-delete-success-test").toFile()
        val snapshot = snapshot()
        val directory = root.resolve(snapshot.id.toString()).apply { mkdirs() }
        directory.resolve("data").writeText("value")
        try {
            val repository = SnapshotStore(FakeSnapshotDao(), root)

            repository.delete(snapshot)

            assertFalse(directory.exists())
            assertTrue(root.listFiles().orEmpty().isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    private fun snapshot(id: Long = 1) = Snapshot(
        id = id,
        appId = "app.id",
        activityId = null,
        screenHeight = 1,
        screenWidth = 1,
        isLandscape = false,
    )

    private class FakeSnapshotDao(
        private val deleteFailure: Exception? = null,
        val snapshotIds: MutableSet<Long> = mutableSetOf(1),
        private val rows: MutableList<Snapshot> = mutableListOf(),
        private val updateGithubAssetFailure: Exception? = null,
    ) : Snapshot.SnapshotDao {
        var markedAssetId: Int? = null

        override suspend fun insert(vararg users: Snapshot): List<Long> = users.map { it.id }

        override suspend fun delete(vararg users: Snapshot): Int {
            deleteFailure?.let { throw it }
            users.forEach { snapshotIds.remove(it.id) }
            rows.removeAll { row -> users.any { it.id == row.id } }
            return users.size
        }

        override fun query(): Flow<List<Snapshot>> = flowOf(rows.toList())

        override suspend fun queryCapturedAt(id: Long): Long? =
            rows.firstOrNull { it.id == id }?.capturedAt

        override suspend fun queryForDiagnostics(limit: Int, since: Long, until: Long, offset: Int): List<Snapshot> = emptyList()

        override suspend fun queryIds(): List<Long> = snapshotIds.toList()

        override suspend fun queryRecentIds(limit: Int): List<Long> = snapshotIds.sortedDescending().take(limit)

        override suspend fun deleteById(id: Long): Int {
            if (!snapshotIds.remove(id)) return 0
            rows.removeAll { it.id == id }
            return 1
        }

        val invalidatedUploads = mutableListOf<Long>()

        override suspend fun deleteGithubAssetId(id: Long) {
            invalidatedUploads += id
            markedAssetId = null
            rows.replaceAll { if (it.id == id) it.copy(githubAssetId = null) else it }
        }

        override suspend fun updateGithubAssetId(id: Long, assetId: Int, expectedAssetId: Int?): Int {
            updateGithubAssetFailure?.let { throw it }
            val index = rows.indexOfFirst { it.id == id && it.githubAssetId == expectedAssetId }
            if (index == -1) return 0
            rows[index] = rows[index].copy(githubAssetId = assetId)
            markedAssetId = assetId
            return 1
        }

        override fun count(): Flow<Int> = flowOf(0)
    }
}

internal fun completeWebp(): ByteArray =
    Base64.getDecoder().decode("UklGRhoAAABXRUJQVlA4TA4AAAAvAAAAAAcQEf0PRET/Aw==")

internal fun completePng(): ByteArray = Base64.getDecoder().decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
)
