package li.gkd.app.util

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.OutputStream

class ImageUtilsTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun albumFileCreatesMissingDirectory() {
        val destFile = File(temporaryFolder.root, "DCIM/li.gkd.app/1_85.WEBP")

        val saved = ImageUtils.writeAlbumFile(destFile) {
            it.write(byteArrayOf(1, 2, 3))
            true
        }

        assertTrue(saved)
        assertArrayEquals(byteArrayOf(1, 2, 3), destFile.readBytes())
    }

    @Test
    fun albumFileIsRemovedWhenEncodingFails() {
        val destFile = File(temporaryFolder.root, "DCIM/li.gkd.app/1_85.WEBP")

        val saved = ImageUtils.writeAlbumFile(destFile) {
            it.write(1)
            false
        }

        assertFalse(saved)
        assertFalse(destFile.exists())
    }

    @Test
    fun albumFileIsRemovedWhenWriteThrows() {
        val destFile = File(temporaryFolder.root, "DCIM/li.gkd.app/1_85.WEBP")

        val saved = ImageUtils.writeAlbumFile(destFile) {
            it.write(1)
            throw IOException("disk full")
        }

        assertFalse(saved)
        assertFalse(destFile.exists())
    }

    @Test
    fun albumFileFailsWhenDirectoryCannotBeCreated() {
        val blocker = temporaryFolder.newFile("DCIM")

        assertFalse(ImageUtils.writeAlbumFile(File(blocker, "li.gkd.app/1_85.WEBP")) { true })
    }

    @Test
    fun pendingMediaItemIsPublishedAfterStreamCloses() {
        val events = mutableListOf<String>()

        val saved = writePendingItem(events, write = { true })

        assertTrue(saved)
        assertEquals(listOf("write", "close", "publish"), events)
    }

    @Test
    fun pendingMediaItemIsDeletedWhenEncodingFails() {
        val events = mutableListOf<String>()

        val saved = writePendingItem(events, write = { false })

        assertFalse(saved)
        assertEquals(listOf("write", "close", "delete"), events)
    }

    @Test
    fun pendingMediaItemIsDeletedWhenWriteThrows() {
        val events = mutableListOf<String>()

        val saved = writePendingItem(events, write = { throw IOException("disk full") })

        assertFalse(saved)
        assertEquals(listOf("write", "close", "delete"), events)
    }

    @Test
    fun pendingMediaItemIsDeletedWhenPublishFails() {
        val events = mutableListOf<String>()

        val saved = writePendingItem(events, write = { true }, publish = false)

        assertFalse(saved)
        assertEquals(listOf("write", "close", "publish", "delete"), events)
    }

    @Test
    fun pendingMediaItemIsDeletedWhenStreamIsUnavailable() {
        val events = mutableListOf<String>()

        val saved = ImageUtils.writePendingMediaItem(
            insert = { "item" },
            openOutputStream = { null },
            write = { true },
            publish = { true },
            delete = { events += "delete" },
        )

        assertFalse(saved)
        assertEquals(listOf("delete"), events)
    }

    @Test
    fun missingMediaItemIsReportedAsFailure() {
        val saved = ImageUtils.writePendingMediaItem<String>(
            insert = { null },
            openOutputStream = { error("stream must not be opened") },
            write = { error("image must not be written") },
            publish = { error("item must not be published") },
            delete = { error("item must not be deleted") },
        )

        assertFalse(saved)
    }

    private fun writePendingItem(
        events: MutableList<String>,
        write: () -> Boolean,
        publish: Boolean = true,
    ): Boolean = ImageUtils.writePendingMediaItem(
        insert = { "item" },
        openOutputStream = { RecordingStream(events) },
        write = {
            events += "write"
            write()
        },
        publish = {
            events += "publish"
            publish
        },
        delete = { events += "delete" },
    )

    private class RecordingStream(private val events: MutableList<String>) : OutputStream() {
        override fun write(b: Int) = Unit

        override fun close() {
            events += "close"
        }
    }
}
