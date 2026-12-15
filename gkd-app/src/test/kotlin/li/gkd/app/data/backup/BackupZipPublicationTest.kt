package li.gkd.app.data.backup

import li.gkd.app.util.ExportFileNames

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class BackupZipPublicationTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val directory: File get() = temporary.root
    private val stem = "gkd-backup-20260923_143205"

    private fun writeZip(file: File, value: String) {
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("db.json"))
            zip.write(value.toByteArray())
            zip.closeEntry()
        }
    }

    private fun readZip(file: File): String = ZipFile(file).use { zip ->
        zip.getInputStream(zip.getEntry("db.json")).bufferedReader().use { it.readText() }
    }

    private fun history(name: String, modified: Long): File = directory.resolve("gkd-backup-$name.zip").also {
        writeZip(it, name)
        assertTrue(it.setLastModified(modified))
    }

    @Test
    fun finalNameAppearsOnlyAfterZipCloses() {
        val archive = publishBackupZip(directory, stem, pruneHistory = false) { staged ->
            assertEquals(directory, staged.parentFile)
            ZipOutputStream(staged.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("db.json"))
                zip.write("record".toByteArray())
                zip.flush()
                assertEquals(listOf(staged), directory.listFiles()!!.toList())
                assertEquals("tmp", staged.extension)
            }
        }
        assertEquals("$stem.zip", archive.name)
        assertEquals(listOf(archive), directory.listFiles()!!.toList())
        assertEquals("record", readZip(archive))
    }

    @Test
    fun failedWriteDiscardsStagingAndPreservesAllHistory() {
        val history = (1..3).map { history("old-$it", 10_000L * it) }
        assertThrows(IOException::class.java) {
            publishBackupZip(directory, stem, pruneHistory = true) { staged ->
                staged.writeText("partial zip")
                throw IOException("compression failed")
            }
        }
        assertEquals(history.toSet(), directory.listFiles()!!.toSet())
        assertEquals(listOf("old-1", "old-2", "old-3"), history.map(::readZip))
    }

    @Test
    fun missingStagedFileCannotPublishOrPruneHistory() {
        val history = (1..3).map { history("old-$it", 10_000L * it) }
        assertThrows(IOException::class.java) {
            publishBackupZip(directory, stem, pruneHistory = true) { staged ->
                writeZip(staged, "complete")
                assertTrue(staged.delete())
            }
        }
        assertEquals(history.toSet(), directory.listFiles()!!.toSet())
    }

    @Test
    fun failedAtomicMoveReleasesClaimAndPreservesExistingArchive() {
        val original = directory.resolve("$stem.zip").also { writeZip(it, "original") }
        assertThrows(IOException::class.java) {
            ExportFileNames.publish(directory.resolve("missing.tmp"), stem, "zip")
        }
        assertEquals(listOf(original), directory.listFiles()!!.toList())
        assertEquals("original", readZip(original))
        val retry = publishBackupZip(directory, stem, pruneHistory = false) { writeZip(it, "retry") }
        assertEquals("$stem-2.zip", retry.name)
        assertEquals("retry", readZip(retry))
    }

    @Test
    fun concurrentSameNameExportsKeepExistingAndPublishDistinctCompleteArchives() {
        val existing = directory.resolve("$stem.zip").also { writeZip(it, "original") }
        val ready = CyclicBarrier(2)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val exports = listOf("first", "second").map { value ->
                executor.submit<File> {
                    publishBackupZip(directory, stem, pruneHistory = false) { staged ->
                        writeZip(staged, value)
                        ready.await(15, TimeUnit.SECONDS)
                    }
                }
            }.map { it.get(20, TimeUnit.SECONDS) }
            assertEquals(setOf("$stem-2.zip", "$stem-3.zip"), exports.map { it.name }.toSet())
            assertEquals(listOf("first", "second"), exports.map(::readZip))
            assertEquals("original", readZip(existing))
            assertEquals((exports + existing).toSet(), directory.listFiles()!!.toSet())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun retentionCountsNewArchiveAndTwoReadableBackupsDespiteLeftovers() {
        val oldest = history("oldest", 10_000L)
        val second = history("second", 20_000L)
        val latest = history("latest", 30_000L)
        directory.resolve("gkd-backup-shell.zip").createNewFile()
        directory.resolve("gkd-backup-truncated.zip").writeBytes(byteArrayOf(0x50, 0x4b, 3, 4))
        val unfinished = directory.resolve(".gkd-backup-old.tmp").also { writeZip(it, "unfinished") }
        val archive = publishBackupZip(directory, stem, pruneHistory = true) { staged ->
            assertTrue(oldest.isFile)
            writeZip(staged, "current")
        }
        assertFalse(oldest.exists())
        assertEquals(listOf("current", "latest", "second"), listOf(archive, latest, second).map(::readZip))
        assertEquals(setOf(archive, latest, second, unfinished), directory.listFiles()!!.toSet())
    }
}
