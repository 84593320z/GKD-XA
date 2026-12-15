package li.gkd.app.service

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AtomicFileWriterTest {
    @Test fun writesAndSyncsBeforeRenameThenSyncsParent() {
        val directory = Files.createTempDirectory("atomic-writer-test").toFile()
        try {
            val target = File(directory, "target")
            val events = mutableListOf<String>()
            val writer = AtomicFileWriter(
                rename = { source, destination ->
                    events += "rename"
                    check(source.renameTo(destination))
                },
                syncFile = { events += "file-sync" },
                syncParent = { events += "parent-sync" },
            )

            writer.write(target, "new-content".toByteArray())

            assertEquals("new-content", target.readText())
            assertEquals(listOf("file-sync", "rename", "parent-sync"), events)
            assertEquals(listOf("target"), directory.list()?.toList())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun renameFailurePreservesOldTarget() {
        val directory = Files.createTempDirectory("atomic-writer-failure").toFile()
        try {
            val target = File(directory, "target").apply { writeText("old-content") }
            val events = mutableListOf<String>()
            val writer = AtomicFileWriter(
                rename = { _, _ ->
                    events += "rename"
                    throw IOException("rename failed")
                },
                syncFile = { events += "file-sync" },
                syncParent = { events += "parent-sync" },
            )

            assertThrows(IOException::class.java) { writer.write(target, "new-content".toByteArray()) }

            assertEquals("old-content", target.readText())
            assertEquals(listOf("file-sync", "rename"), events)
            assertEquals(listOf("target"), directory.list()?.toList())
        } finally {
            directory.deleteRecursively()
        }
    }
}
