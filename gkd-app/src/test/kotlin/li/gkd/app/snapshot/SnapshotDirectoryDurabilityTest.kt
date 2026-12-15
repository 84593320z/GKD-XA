package li.gkd.app.snapshot

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class SnapshotDirectoryDurabilityTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun syncsStagedFilesAndDirectoriesAndParentBeforePublishing() = runBlocking {
        val root = temporaryFolder.root
        val staging = root.resolve(".123.tmp")
        val target = root.resolve("123")
        val syncedDirectories = mutableListOf<String>()
        var published = false

        commitSnapshotDirectory(
            layout = SnapshotFileLayout(root),
            id = 123,
            write = { files ->
                files.snapshotFile.writeText("data")
                val nested = files.directory.resolve("nodes")
                check(nested.mkdirs())
                nested.resolve("nodes.json").writeText("nodes")
            },
            publish = {
                assertTrue(target.resolve("123.json").isFile)
                assertTrue(target.resolve("nodes/nodes.json").isFile)
                assertTrue(syncedDirectories.contains(staging.resolve("nodes").absolutePath))
                assertTrue(syncedDirectories.contains(staging.absolutePath))
                assertTrue(syncedDirectories.last() == root.absolutePath)
                published = true
            },
            syncDirectory = { directory -> syncedDirectories += directory.absolutePath },
        )

        assertTrue(published)
    }

    @Test
    fun parentSyncFailureDoesNotPublishOrLeaveVisibleSnapshot() {
        val root = temporaryFolder.root
        val target = root.resolve("123")
        var published = false

        assertThrows(IOException::class.java) {
            runBlocking {
                commitSnapshotDirectory(
                    layout = SnapshotFileLayout(root),
                    id = 123,
                    write = { files -> files.snapshotFile.writeText("data") },
                    publish = { published = true },
                    syncDirectory = { directory ->
                        if (directory == root && target.exists()) throw IOException("directory sync failed")
                    },
                )
            }
        }

        assertFalse(published)
        assertFalse(target.exists())
        assertFalse(root.resolve(".123.tmp").exists())
    }
}
