package li.gkd.app.snapshot

import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

internal enum class RecoveryImage { COMPLETE, MISSING_OR_CORRUPT, UNKNOWN }

// Recovery is exceptional and runs on IO. Do not allocate unbounded bitmaps on startup.
private const val MAX_RECOVERY_PIXELS = 16L * 1024 * 1024
private const val MAX_RECOVERY_BYTES = 32L * 1024 * 1024

/** Only a complete decode may authorize deleting a backup. An IO failure preserves both copies. */
internal fun File.recoveryImageStatus(): RecoveryImage {
    try {
        if (Files.notExists(toPath(), NOFOLLOW_LINKS)) return RecoveryImage.MISSING_OR_CORRUPT
        if (!Files.isRegularFile(toPath(), NOFOLLOW_LINKS)) return RecoveryImage.UNKNOWN
        val webp = RandomAccessFile(this, "r").use { source ->
            val size = source.length()
            if (size > MAX_RECOVERY_BYTES) return RecoveryImage.UNKNOWN
            if (size < 20) return RecoveryImage.MISSING_OR_CORRUPT
            when (source.readInt()) {
                0x52494646 -> { // RIFF size includes the WEBP tag but excludes the first 8 bytes.
                    val declaredSize = Integer.reverseBytes(source.readInt()).toUInt().toLong() + 8
                    if (declaredSize != size || source.readInt() != 0x57454250) {
                        return RecoveryImage.MISSING_OR_CORRUPT
                    }
                    true
                }
                0x89504e47.toInt() -> {
                    // Some decoders return all pixels even when the final PNG chunk was lost.
                    source.seek(size - 12)
                    if (source.readInt() != 0 || source.readLong() != 0x49454e44ae426082L) {
                        return RecoveryImage.MISSING_OR_CORRUPT
                    }
                    false
                }
                else -> return RecoveryImage.UNKNOWN
            }
        }
        if (Build.VERSION.SDK_INT >= 28) return decodeRecoveryImage(this)
        // BitmapFactory can return partial PNGs without reporting a failure on API 26/27.
        if (!webp) return RecoveryImage.UNKNOWN
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(absolutePath, bounds)
        if (!withinRecoveryLimit(bounds.outWidth, bounds.outHeight)) return RecoveryImage.UNKNOWN
        val bitmap = BitmapFactory.decodeFile(absolutePath) ?: return RecoveryImage.UNKNOWN
        bitmap.recycle()
        return RecoveryImage.COMPLETE
    } catch (_: IOException) {
        return RecoveryImage.UNKNOWN
    } catch (_: RuntimeException) {
        return RecoveryImage.UNKNOWN
    } catch (_: OutOfMemoryError) {
        return RecoveryImage.UNKNOWN
    }
}

private fun withinRecoveryLimit(width: Int, height: Int) =
    width > 0 && height > 0 && width.toLong() * height <= MAX_RECOVERY_PIXELS

@RequiresApi(28)
private fun decodeRecoveryImage(file: File): RecoveryImage {
    return try {
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
            if (!withinRecoveryLimit(info.size.width, info.size.height) || info.isAnimated) {
                throw IOException("Unsupported snapshot image dimensions or animation")
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setOnPartialImageListener { false }
        }
        bitmap.recycle()
        RecoveryImage.COMPLETE
    } catch (error: ImageDecoder.DecodeException) {
        when (error.error) {
            ImageDecoder.DecodeException.SOURCE_INCOMPLETE,
            ImageDecoder.DecodeException.SOURCE_MALFORMED_DATA -> RecoveryImage.MISSING_OR_CORRUPT
            else -> RecoveryImage.UNKNOWN
        }
    }
}
