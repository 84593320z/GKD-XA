package li.gkd.app.data.snapshot

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.runBlocking
import li.gkd.db.Snapshot
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [ScreenshotReplacementBitmapFactoryShadow::class])
class SnapshotScreenshotReplacementTest {
    @get:Rule val tempDir = TemporaryFolder()

    @Test
    fun oversizedReplacementIsRejectedBeforePixelDecode() = runBlocking {
        assertRejected(png(width = 10_000, height = 5_000), 10_000 to 5_000)
    }

    @Test
    fun truncatedPngIsRejectedBeforePixelDecode() = runBlocking {
        assertRejected(png(width = 2, height = 2).copyOf(16), -1 to -1)
    }

    private suspend fun assertRejected(replacement: ByteArray, replacementBounds: Pair<Int, Int>) {
        ScreenshotReplacementBitmapFactoryShadow.boundsReads.clear()
        val root = tempDir.newFolder()
        val snapshot = Snapshot(
            id = 1,
            appId = "test.app",
            activityId = null,
            screenHeight = 2,
            screenWidth = 2,
            isLandscape = false,
        )
        val daoType = Snapshot.SnapshotDao::class.java
        val dao = daoType.cast(Proxy.newProxyInstance(daoType.classLoader, arrayOf(daoType)) { _, method, _ ->
            throw AssertionError("Rejected replacement called SnapshotDao.${method.name}")
        })
        val store = SnapshotStore(dao, root)
        val original = png(width = 2, height = 2)
        val image = store.screenshotFile(snapshot.id).apply {
            check(parentFile!!.mkdirs())
            writeBytes(original)
        }

        assertFalse(store.replaceScreenshot(snapshot, replacement))
        assertEquals(listOf(2 to 2, replacementBounds), ScreenshotReplacementBitmapFactoryShadow.boundsReads)
        assertArrayEquals(original, image.readBytes())
        assertEquals(listOf(image.name), image.parentFile!!.list()!!.toList())
    }

    /** Produce a valid grayscale PNG a row at a time, without allocating a bitmap. */
    private fun png(width: Int, height: Int): ByteArray {
        val header = ByteBuffer.allocate(13)
            .putInt(width).putInt(height).put(8).putInt(0).array()
        val pixelData = ByteArrayOutputStream()
        DeflaterOutputStream(pixelData).use { compressor ->
            val scanline = ByteArray(width + 1) // No filter, black pixels.
            repeat(height) { compressor.write(scanline) }
        }
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeLong(0x89504E470D0A1A0AuL.toLong())
            out.writeChunk("IHDR", header)
            out.writeChunk("IDAT", pixelData.toByteArray())
            out.writeChunk("IEND", ByteArray(0))
        }
        return bytes.toByteArray()
    }

    private fun DataOutputStream.writeChunk(type: String, data: ByteArray) {
        val name = type.encodeToByteArray()
        val crc = CRC32().apply { update(name); update(data) }
        writeInt(data.size)
        write(name)
        write(data)
        writeInt(crc.value.toInt())
    }
}

/** Inspect genuine PNG input headers and fail at the API boundary if a bitmap would be allocated. */
@Implements(BitmapFactory::class)
class ScreenshotReplacementBitmapFactoryShadow {
    companion object {
        val boundsReads = mutableListOf<Pair<Int, Int>>()

        @JvmStatic
        @Implementation
        fun decodeFile(path: String): Bitmap? = decodeFile(path, null)

        @JvmStatic
        @Implementation
        fun decodeFile(path: String, options: BitmapFactory.Options?): Bitmap? =
            java.io.File(path).inputStream().use { readBounds(it, options) }

        @JvmStatic
        @Implementation
        fun decodeByteArray(data: ByteArray, offset: Int, length: Int): Bitmap? =
            decodeByteArray(data, offset, length, null)

        @JvmStatic
        @Implementation
        fun decodeByteArray(data: ByteArray, offset: Int, length: Int, options: BitmapFactory.Options?): Bitmap? =
            data.inputStream(offset, length).use { readBounds(it, options) }

        private fun readBounds(source: InputStream, options: BitmapFactory.Options?): Bitmap? {
            if (options?.inJustDecodeBounds != true) throw AssertionError("Unexpected full bitmap decode")
            val bounds = try {
                MemoryCacheImageInputStream(source).use { input ->
                    val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull()
                    if (reader == null) {
                        -1 to -1
                    } else {
                        try {
                            reader.input = input
                            reader.getWidth(0) to reader.getHeight(0)
                        } finally {
                            reader.dispose()
                        }
                    }
                }
            } catch (_: IOException) {
                -1 to -1
            }
            options.outWidth = bounds.first
            options.outHeight = bounds.second
            boundsReads += bounds
            return null
        }
    }
}
