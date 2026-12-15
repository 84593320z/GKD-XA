package li.gkd.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class ZipUtilsTest {
    @Test
    fun nestedBackupEntriesUsePortableZipPathsAndRoundTrip() {
        val directory = Files.createTempDirectory("gkd-zip-roundtrip").toFile()
        try {
            val subscriptions = directory.resolve("subscription").apply { mkdir() }
            subscriptions.resolve("42.json").writeText("{}")
            val archive = directory.resolve("output.zip")
            ZipUtils.zipFiles(listOf(subscriptions), archive)
            ZipFile(archive).use { zip ->
                assertEquals("subscription/42.json", zip.entries().asSequence().single().name)
            }
            val output = directory.resolve("restored")
            ZipUtils.unzipFile(archive, output)
            assertEquals("{}", output.resolve("subscription/42.json").readText())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun unzipRejectsEntryOutsideDestination() {
        val directory = Files.createTempDirectory("gkd-zip-path-test").toFile()
        try {
            val zipFile = directory.resolve("input.zip")
            ZipOutputStream(zipFile.outputStream()).use { output ->
                output.putNextEntry(ZipEntry("../escaped.txt"))
                output.write("escaped".toByteArray())
                output.closeEntry()
            }

            assertThrows(IOException::class.java) {
                ZipUtils.unzipFile(zipFile, directory.resolve("output"))
            }
            assertFalse(directory.resolve("escaped.txt").exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun unzipEnforcesActualEntrySize() {
        val directory = Files.createTempDirectory("gkd-zip-size-test").toFile()
        try {
            val zipFile = directory.resolve("input.zip")
            ZipOutputStream(zipFile.outputStream()).use { output ->
                output.putNextEntry(ZipEntry("value.txt"))
                output.write("12345".toByteArray())
                output.closeEntry()
            }

            assertThrows(IOException::class.java) {
                ZipUtils.unzipFile(
                    zipFile,
                    directory.resolve("output"),
                    ZipUtils.ExtractLimits(maxEntryBytes = 4),
                )
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun unzipExtractsValidEntries() {
        val directory = Files.createTempDirectory("gkd-zip-valid-test").toFile()
        try {
            val zipFile = directory.resolve("input.zip")
            ZipOutputStream(zipFile.outputStream()).use { output ->
                output.putNextEntry(ZipEntry("store/value.txt"))
                output.write("value".toByteArray())
                output.closeEntry()
            }
            val output = directory.resolve("output")

            ZipUtils.unzipFile(zipFile, output)

            assertEquals("value", output.resolve("store/value.txt").readText())
        } finally {
            directory.deleteRecursively()
        }
    }
}
