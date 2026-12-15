package li.gkd.app.util

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportFileNamesTest {
    @Test
    fun repeatedExportsReserveDifferentFilesWithoutReplacingTheFirst() {
        val directory = Files.createTempDirectory("gkd-export-names-test").toFile()
        try {
            val first = ExportFileNames.reserve(directory, "gkd-backup-20260923_143205", "zip")
            first.writeText("original")

            val second = ExportFileNames.reserve(directory, "gkd-backup-20260923_143205", "zip")

            assertEquals("gkd-backup-20260923_143205-2.zip", second.name)
            assertEquals("original", first.readText())
            assertTrue(second.isFile)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun snapshotNameSkipsExistingArchivesInTheSameSecond() {
        val taken = setOf("App-20260923_143205.zip", "App-20260923_143205-2.zip")

        assertEquals(
            "App-20260923_143205-3.zip",
            ExportFileNames.availableName("App-20260923_143205", "zip", taken::contains),
        )
    }

    @Test
    fun failedLegacyDownloadCopyNeverLeavesVisibleFinalNameOrDeletesSource() {
        val directory = Files.createTempDirectory("gkd-download-publish-test").toFile()
        val source = directory.resolveSibling("${directory.name}-source.zip").apply { writeText("complete source") }
        try {
            assertThrows(IOException::class.java) {
                ExportFileNames.copyAndPublish(source, directory) { input, output ->
                    assertFalse(directory.resolve(source.nameWithoutExtension + ".zip").exists())
                    output.write(input.readNBytes(4))
                    throw IOException("copy interrupted")
                }
            }

            assertFalse(directory.resolve(source.nameWithoutExtension + ".zip").exists())
            assertTrue(source.isFile)
            assertEquals("complete source", source.readText())
            assertFalse(directory.listFiles().orEmpty().any { it.name.endsWith(".tmp") })
        } finally {
            directory.deleteRecursively()
            source.delete()
        }
    }

    @Test
    fun legacyDownloadPublishesOnlySyncedCompleteFileWithoutReplacingExistingDownload() {
        val directory = Files.createTempDirectory("gkd-download-publish-test").toFile()
        val source = directory.resolveSibling("${directory.name}-source.zip").apply { writeText("complete archive") }
        try {
            val existing = directory.resolve("${source.nameWithoutExtension}.zip").apply { writeText("user file") }
            val published = ExportFileNames.copyAndPublish(source, directory)

            assertEquals("${source.nameWithoutExtension}-2.zip", published.name)
            assertEquals("user file", existing.readText())
            assertEquals("complete archive", published.readText())
            assertTrue(source.isFile)
            assertFalse(directory.listFiles().orEmpty().any { it.name.endsWith(".tmp") })
        } finally {
            directory.deleteRecursively()
            source.delete()
        }
    }

    @Test
    fun mediaStorePublishRequiresExactlyOneUpdatedRow() {
        ExportFileNames.requireMediaStorePublishSucceeded(1)
        assertThrows(IllegalStateException::class.java) {
            ExportFileNames.requireMediaStorePublishSucceeded(0)
        }
        assertThrows(IllegalStateException::class.java) {
            ExportFileNames.requireMediaStorePublishSucceeded(2)
        }
    }
}
