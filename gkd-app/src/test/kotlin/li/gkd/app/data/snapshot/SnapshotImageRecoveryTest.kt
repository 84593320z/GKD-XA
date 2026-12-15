package li.gkd.app.data.snapshot

import android.app.Application
import kotlinx.coroutines.runBlocking
import li.gkd.app.snapshot.SnapshotFileLayout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SnapshotImageRecoveryTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun missingOrHeaderOnlyWebpRestoresRealBackupAndInvalidatesUploadOnce() = runBlocking {
        val headerOnly = "RIFF\u0004\u0000\u0000\u0000WEBP".encodeToByteArray()
        for (published in listOf(null, headerOnly, completeWebp().copyOf(30))) {
            val files = SnapshotFileLayout(temporary.newFolder()).committed(1)
            assertTrue(files.directory.mkdir())
            if (published != null) files.webpFile.writeBytes(published)
            val backup = files.directory.resolve(".1.webp.replace-01234567-abcd-1234-abcd-0123456789ab")
            backup.writeBytes(completeWebp())
            val partial = files.directory.resolve(".1.webp.123.tmp").apply { writeBytes(headerOnly) }
            var invalidations = 0

            repeat(2) { files.recoverInterruptedScreenshotReplacement { invalidations++ } }

            assertArrayEquals(completeWebp(), files.webpFile.readBytes())
            assertFalse(backup.exists())
            assertFalse(partial.exists())
            assertEquals(1, invalidations)
        }
    }

    @Test
    fun corruptPixelsWithIntactContainerCannotDestroyOnlyCompleteCopy() = runBlocking {
        val files = SnapshotFileLayout(temporary.root).committed(1)
        assertTrue(files.directory.mkdir())
        val corrupt = completeWebp().apply { fill(0, 25, size) }
        files.webpFile.writeBytes(corrupt)
        val backup = files.directory.resolve(".1.webp.replace-01234567-abcd-1234-abcd-0123456789ab")
        backup.writeBytes(completeWebp())
        val newer = files.directory.resolve(".1.webp.replace-aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        newer.writeBytes(corrupt)
        assertTrue(backup.setLastModified(10_000))
        assertTrue(newer.setLastModified(20_000))

        repeat(2) { files.recoverInterruptedScreenshotReplacement {} }

        // A codec may classify undecodable pixels as corrupt or as an indeterminate IO failure.
        assertTrue(files.webpFile.readBytes().contentEquals(completeWebp()) ||
            (backup.isFile && backup.readBytes().contentEquals(completeWebp())))
    }

    @Test
    fun legacyPngCannotMaskAnUnreadableNewerWebpDuringCleanup() = runBlocking {
        val files = SnapshotFileLayout(temporary.root).committed(1)
        assertTrue(files.directory.mkdir())
        files.snapshotFile.writeText("{}")
        files.legacyPngFile.writeBytes(completePng())
        assertTrue(files.canDiscardStagedDirectory)
        files.webpFile.writeText("truncated")
        val staged = files.directory.resolve(".1.webp.123.tmp").apply { writeBytes(completeWebp()) }

        files.recoverInterruptedScreenshotReplacement {}

        assertFalse(files.canDiscardStagedDirectory)
        assertArrayEquals(completeWebp(), staged.readBytes())
        assertArrayEquals(completePng(), files.legacyPngFile.readBytes())
    }

    @Test
    fun healthyPublishedWebpWinsOverStagedOriginal() = runBlocking {
        val files = SnapshotFileLayout(temporary.root).committed(1)
        assertTrue(files.directory.mkdir())
        files.webpFile.writeBytes(completeWebp())
        assertTrue(files.webpFile.setLastModified(10_000))
        val backup = files.directory.resolve(".1.webp.replace-01234567-abcd-1234-abcd-0123456789ab")
        backup.writeBytes(completeWebp())
        assertTrue(backup.setLastModified(20_000))

        files.recoverInterruptedScreenshotReplacement {}

        assertEquals(10_000L, files.webpFile.lastModified())
        assertFalse(backup.exists())
    }
}
