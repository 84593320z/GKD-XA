package li.gkd.app.util

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal class DownloadPublishException(cause: IllegalStateException? = null) :
    IllegalStateException("MediaStore did not publish the exported file", cause)

object ExportFileNames {
    private val timestampFormatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.ROOT)

    private fun name(stem: String, extension: String, suffix: Int): String =
        "$stem${if (suffix == 1) "" else "-$suffix"}${if (extension.isEmpty()) "" else ".$extension"}"

    fun timestamp(timeMillis: Long, zoneId: ZoneId = ZoneId.systemDefault()): String =
        timestampFormatter.format(Instant.ofEpochMilli(timeMillis).atZone(zoneId))

    fun availableName(stem: String, extension: String, isTaken: (String) -> Boolean): String {
        var suffix = 1
        while (true) {
            val candidate = name(stem, extension, suffix)
            if (!isTaken(candidate)) return candidate
            suffix++
        }
    }

    /** Publishes a completed file next to its staging path without exposing an empty final name. */
    internal fun publish(staged: File, stem: String, extension: String): File {
        val source = staged.toPath()
        var suffix = 1
        while (true) {
            val target = source.resolveSibling(name(stem, extension, suffix++))
            // ATOMIC_MOVE can replace a target on Unix. Claim this name between publishers
            // and check the final path under the claim, including dangling symlinks.
            val claim = target.resolveSibling(".${target.fileName}.pending").toFile()
            if (!claim.createNewFile()) continue
            try {
                if (Files.exists(target, NOFOLLOW_LINKS)) continue
                return Files.move(source, target, ATOMIC_MOVE).toFile()
            } finally {
                claim.delete()
            }
        }
    }

    fun reserve(directory: File, stem: String, extension: String): File {
        var suffix = 1
        while (true) {
            val file = directory.resolve(name(stem, extension, suffix))
            if (file.createNewFile()) return file
            suffix++
        }
    }

    /** Copy into a private same-directory staging file, sync it, then atomically publish it. */
    internal fun copyAndPublish(
        source: File,
        directory: File,
        copy: (InputStream, OutputStream) -> Unit = { input, output -> input.copyTo(output) },
    ): File {
        val staged = File.createTempFile(".gkd-export-", ".tmp", directory)
        try {
            FileInputStream(source).use { input ->
                FileOutputStream(staged).use { output ->
                    copy(input, output)
                    output.fd.sync()
                }
            }
            return publish(staged, source.nameWithoutExtension, source.extension)
        } catch (failure: Throwable) {
            staged.delete()
            throw failure
        }
    }

    internal fun requireMediaStorePublishSucceeded(updatedRows: Int) {
        if (updatedRows != 1) throw DownloadPublishException()
    }
}
