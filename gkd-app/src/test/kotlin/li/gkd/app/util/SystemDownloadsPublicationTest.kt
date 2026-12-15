package li.gkd.app.util

import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import li.gkd.app.text.UiStrings
import li.gkd.app.ui.share.safeUiErrorLogSummary
import li.gkd.app.ui.share.safeUiErrorMessage
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SystemDownloadsPublicationTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun backupIsDeletedOnlyAfterSuccessfulPublication() = runTest {
        val source = temporary.newFile("backup.zip").apply { writeText("complete backup") }
        val downloads = temporary.newFolder("downloads")
        var deletes = 0
        val saved = FolderUtils.saveBackupToDownloads(
            create = { source },
            delete = { file ->
                assertEquals("complete backup", downloads.resolve(file.name).readText())
                assertTrue(file.delete())
                deletes++
            },
        ) { file -> ExportFileNames.copyAndPublish(file, downloads).isFile }

        assertTrue(saved)
        assertEquals(1, deletes)
        assertFalse(source.exists())
    }

    @Test
    fun deniedBackupSaveRetainsSource() = runTest {
        val source = temporary.newFile("backup.zip").apply { writeText("complete backup") }
        val saved = FolderUtils.saveBackupToDownloads(
            create = { source },
            delete = { throw AssertionError("denied backup was deleted") },
        ) { false }

        assertFalse(saved)
        assertEquals("complete backup", source.readText())
    }

    @Test
    fun failedMediaStorePublicationRetainsBackupAndShowsOnlyLocalizedHint() = runTest {
        val source = temporary.newFile("backup.zip").apply { writeText("complete backup") }
        for (rows in listOf(0, 2)) {
            try {
                FolderUtils.saveBackupToDownloads(
                    create = { source },
                    delete = { throw AssertionError("failed backup was deleted") },
                ) {
                    SystemDownloads.publishMediaStoreFile { rows }
                    true
                }
                throw AssertionError("$rows updated rows must fail publication")
            } catch (error: DownloadPublishException) {
                assertEquals(UiStrings.download_file_publish_failed, safeUiErrorMessage(error))
                assertEquals("UI operation failed [download_publish]", safeUiErrorLogSummary(error))
                assertEquals("complete backup", source.readText())
            }
        }
    }

    @Test
    fun cancelledPublicationPreservesCancellationAndBackup() = runTest {
        val source = temporary.newFile("backup.zip").apply { writeText("complete backup") }
        val cancelled = CancellationException("cancelled during publish")
        try {
            FolderUtils.saveBackupToDownloads(
                create = { source },
                delete = { throw AssertionError("cancelled backup was deleted") },
            ) {
                SystemDownloads.publishMediaStoreFile { throw cancelled }
                true
            }
            throw AssertionError("cancellation was swallowed")
        } catch (error: CancellationException) {
            assertSame(cancelled, error)
            assertEquals("complete backup", source.readText())
        }
    }

    @Test
    fun providerDetailsAreNeverUsedAsUiTextOrLogSummary() {
        SystemDownloads.publishMediaStoreFile { 1 }
        val providerError = IllegalStateException("provider /private/file?token=secret")
        val failure = assertThrows(DownloadPublishException::class.java) {
            SystemDownloads.publishMediaStoreFile { throw providerError }
        }
        assertSame(providerError, failure.cause)
        assertEquals(UiStrings.download_file_publish_failed, safeUiErrorMessage(failure))
        assertEquals(UiStrings.download_file_publish_failed, safeUiErrorMessage(IOException(failure)))
        assertEquals("UI operation failed [download_publish]", safeUiErrorLogSummary(failure))
        assertEquals(UiStrings.exception_unknown, safeUiErrorMessage(providerError))
        assertEquals(UiStrings.exception_unknown, safeUiErrorMessage(IllegalStateException(failure.message)))
    }

    @Test
    fun legacyCopyPublishesOnlyCompleteArchiveAndRetainsSource() {
        val root = Files.createTempDirectory("gkd-download-publication").toFile()
        try {
            val source = root.resolve("source.zip").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
            val destination = root.resolve("downloads").apply { mkdir() }

            val published = ExportFileNames.copyAndPublish(source, destination)

            assertEquals("source.zip", published.name)
            assertArrayEquals(byteArrayOf(1, 2, 3, 4), published.readBytes())
            assertTrue(source.isFile)
            assertEquals(listOf("source.zip"), destination.list()?.toList())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun failedLegacyCopyLeavesNoVisibleFinalOrStagingFileAndRetainsSource() {
        val root = Files.createTempDirectory("gkd-download-failure").toFile()
        try {
            val source = root.resolve("source.zip").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
            val destination = root.resolve("downloads").apply { mkdir() }

            try {
                ExportFileNames.copyAndPublish(source, destination) { _, output ->
                    output.write(byteArrayOf(1, 2))
                    throw IOException("injected copy failure")
                }
                throw AssertionError("copy failure must be reported")
            } catch (expected: IOException) {
                assertEquals("injected copy failure", expected.message)
            }

            assertTrue(source.isFile)
            assertEquals(emptyList<String>(), destination.list()?.toList())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun mediaStoreRefusesZeroOrMultipleRowsOnPublish() {
        ExportFileNames.requireMediaStorePublishSucceeded(1)
        for (rows in listOf(0, 2)) {
            try {
                ExportFileNames.requireMediaStorePublishSucceeded(rows)
                throw AssertionError("$rows updated rows must not be reported as published")
            } catch (expected: IllegalStateException) {
                assertFalse(expected.message.isNullOrBlank())
            }
        }
    }
}
