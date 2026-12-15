package li.gkd.app.feature.snapshot

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import li.gkd.app.data.snapshot.snapshotUploadPersistenceKey
import li.gkd.app.store.GithubUploadRecoveryRecord
import li.gkd.app.store.GithubUploadRecoveryStore
import li.gkd.app.text.UiStrings
import li.gkd.app.ui.component.GithubUploadState
import li.gkd.app.ui.component.GithubUploadStatus
import li.gkd.app.util.IMPORT_SHORT_URL
import li.gkd.db.Snapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest

class SnapshotUploadItemTest {
    private val snapshot = Snapshot(
        id = 1_790_143_200_000L,
        appId = "com.private.example",
        activityId = "com.private.example.MainActivity",
        screenHeight = 2400,
        screenWidth = 1080,
        isLandscape = false,
        capturedAt = 1_790_143_199_999L,
    )

    @Test
    fun persistenceKeyIsOpaqueDeterministicSha256() {
        val key = snapshotUploadPersistenceKey(snapshot, screenshotModifiedAt = 1_790_143_200_123L)

        assertTrue(Regex("^snapshot:[0-9a-f]{64}$").matches(key))
        assertEquals(key, snapshotUploadPersistenceKey(snapshot.copy(), screenshotModifiedAt = 1_790_143_200_123L))
        assertFalse(key.contains(snapshot.appId))
        assertFalse(key.contains(snapshot.activityId!!))
        assertFalse(key.contains(snapshot.id.toString()))
    }

    @Test
    fun persistenceKeyChangesWithSnapshotVersion() {
        val key = snapshotUploadPersistenceKey(snapshot, screenshotModifiedAt = 1_790_143_200_123L)

        assertFalse(key == snapshotUploadPersistenceKey(snapshot, screenshotModifiedAt = 1_790_143_200_124L))
        assertFalse(key == snapshotUploadPersistenceKey(snapshot.copy(activityId = "com.private.example.OtherActivity"), screenshotModifiedAt = 1_790_143_200_123L))
        assertFalse(key == snapshotUploadPersistenceKey(snapshot.copy(capturedAt = snapshot.capturedAt!! + 1), screenshotModifiedAt = 1_790_143_200_123L))
    }

    @Test
    fun legacyVersionIsFrozenAtLookupBeforeDelayedReconciliation() = runBlocking {
        val root = Files.createTempDirectory("gkd-upload-legacy-lookup").toFile()
        try {
            val image = root.resolve("image").apply { writeText("original") }
            val digest = MessageDigest.getInstance("SHA-256").digest(image.readBytes()).toHexString()
            val item = createSnapshotUploadItem(
                snapshot, "snapshot", replaceExisting = true,
                screenshot = { image }, buildArchive = { error("must not reupload") }, releaseArchive = {},
                markUploaded = { previous, id, modifiedAt, replace, hash ->
                    assertEquals(7, previous.githubAssetId)
                    assertEquals(42, id)
                    assertEquals(20_000L, modifiedAt)
                    assertTrue(replace)
                    assertEquals(digest, hash)
                    MessageDigest.getInstance("SHA-256").digest(image.readBytes()).toHexString() == hash
                },
            )
            assertTrue(image.setLastModified(20_000L))
            val key = snapshotUploadPersistenceKey(snapshot, 20_000L)
            val record = GithubUploadRecoveryRecord(key, IMPORT_SHORT_URL + 42, 7)
            val recovery = checkNotNull(item.snapshotRecovery)
            val match = checkNotNull(recovery.findMatch(listOf(record)))
            assertEquals(key, match.persistenceKey)
            assertTrue(recovery.reconcile(match))
            image.writeText("replaced")
            assertTrue(image.setLastModified(20_000L))
            assertFalse(recovery.reconcile(match))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun archiveFailureDoesNotDisplayPrivatePathOrExceptionText() = runBlocking {
        val root = Files.createTempDirectory("gkd-upload-message").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val state = GithubUploadState(
                scope = scope, onOpenCookieHelp = {}, cookieFlowOverride = MutableStateFlow("cookie"),
                recoveryStore = GithubUploadRecoveryStore(root.resolve("journal.json")) {},
                fileUploader = { _, _, _, _ -> error("must not upload") },
            )
            val item = createSnapshotUploadItem(
                snapshot, "snapshot", replaceExisting = false,
                screenshot = { root.resolve("image") },
                buildArchive = { throw IOException("/private/example/secret.png") },
                releaseArchive = {}, markUploaded = { _, _, _, _, _ -> false },
            )
            assertTrue(state.startTask(item))
            val finished = withTimeout(5_000) {
                state.statusFlow.filterIsInstance<GithubUploadStatus.Finished>().first()
            }
            assertEquals(listOf("snapshot" to UiStrings.exception_io_failure), finished.failures)
        } finally {
            scope.cancel()
            root.deleteRecursively()
        }
    }
}
