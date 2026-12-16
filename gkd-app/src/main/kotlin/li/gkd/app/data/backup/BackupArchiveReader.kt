package li.gkd.app.data.backup

import android.net.Uri
import li.gkd.app.text.UiStrings
import li.gkd.app.app
import li.gkd.app.util.ZipUtils
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

object BackupArchiveReader {
    private data class ArchiveEntryName(val name: String, val isDirectory: Boolean)

    fun extract(uri: Uri, archiveFile: File, destination: File) {
        copyArchive(uri, archiveFile)
        rejectNonBackupArchive(archiveFile)
        ZipUtils.unzipFile(archiveFile, destination)
    }

    /**
     * Diagnostic/log archives share a few payload paths with restorable backups. Identify them
     * from ZIP entry names only, before extracting or parsing any archive-provided text.
     * A missing db.json alone is not enough to reject an archive: legacy partial body backups are
     * supported by the restore path.
     */
    private fun rejectNonBackupArchive(archiveFile: File) {
        val entries = ZipFile(archiveFile).use { zip ->
            buildList {
                val enumeration = zip.entries()
                while (enumeration.hasMoreElements()) {
                    val entry = enumeration.nextElement()
                    add(ArchiveEntryName(normalizeEntryName(entry.name), entry.isDirectory))
                }
            }
        }

        val hasDiagnosticMarker = entries.any { name ->
            val normalized = name.name.lowercase()
            normalized == DIAGNOSTIC_EXPORT_MARKER || normalized == DIAGNOSTICS_DIRECTORY ||
                normalized.startsWith("$DIAGNOSTICS_DIRECTORY/")
        }
        if (hasDiagnosticMarker) {
            throw IOException("Diagnostic archives cannot be imported as backups")
        }

        val hasDatabaseImage = entries.any {
            !it.isDirectory && it.name.lowercase() == "$PLUS_DATABASE_DIRECTORY/$PLUS_DATABASE_FILE"
        }
        val hasMetadata = entries.any {
            !it.isDirectory && it.name.lowercase() == "$PLUS_METADATA_DIRECTORY/$PLUS_METADATA_FILE"
        }
        val hasLogPayload = entries.any {
            !it.isDirectory && it.name.lowercase().startsWith("$PLUS_LOG_DIRECTORY/")
        }
        // Require multiple independent layout markers to avoid rejecting an unrelated partial
        // backup merely because it contains a file or directory named "log".
        if ((hasDatabaseImage && hasMetadata) ||
            (hasDatabaseImage && hasLogPayload) ||
            (hasMetadata && hasLogPayload)
        ) {
            throw IOException("GKD-Plus log archives cannot be imported as backups")
        }

        val hasDatabaseMetadata = entries.any { !it.isDirectory && it.name == "db.json" }
        if (!hasDatabaseMetadata && !isBodyOnlyPartialBackup(entries)) {
            throw IOException("Backup archive has no database metadata")
        }
    }

    /** The only documented no-db restore input is a set of subscription bodies from a partial backup. */
    private fun isBodyOnlyPartialBackup(entries: List<ArchiveEntryName>): Boolean {
        if (entries.isEmpty()) return false
        var hasSubscriptionBody = false
        for (entry in entries) {
            if (entry.isDirectory && entry.name == "subscription") continue // Explicit ZIP directory entry.
            if (entry.isDirectory || !SUBSCRIPTION_BODY_ENTRY.matches(entry.name)) return false
            hasSubscriptionBody = true
        }
        return hasSubscriptionBody
    }

    private fun normalizeEntryName(name: String): String {
        val segments = mutableListOf<String>()
        for (segment in name.replace('\\', '/').split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> {
                    // Keep root-escaping paths distinct; the ZIP extractor remains responsible
                    // for rejecting them, and marker matching must not reinterpret them as root.
                    if (segments.isEmpty()) return "\\u0000$name"
                    segments.removeAt(segments.lastIndex)
                }
                else -> segments += segment
            }
        }
        return segments.joinToString("/")
    }

    private const val DIAGNOSTIC_EXPORT_MARKER = "diagnostic-export.txt"
    private const val DIAGNOSTICS_DIRECTORY = "diagnostics"
    private const val PLUS_DATABASE_DIRECTORY = "db"
    private const val PLUS_DATABASE_FILE = "gkd.db"
    private const val PLUS_METADATA_DIRECTORY = "metadata"
    private const val PLUS_METADATA_FILE = "gkd.json"
    private const val PLUS_LOG_DIRECTORY = "log"
    private val SUBSCRIPTION_BODY_ENTRY = Regex("subscription/-?[0-9]+[.]json")

    private fun copyArchive(uri: Uri, archiveFile: File) {
        val input = app.contentResolver.openInputStream(uri)
            ?: throw IOException(UiStrings.backup_read_failed)
        input.use {
            archiveFile.outputStream().use { output ->
                val buffer = ByteArray(BUFFER_SIZE)
                var copiedBytes = 0L
                while (true) {
                    val size = input.read(buffer)
                    if (size < 0) break
                    copiedBytes += size
                    if (copiedBytes > MAX_ARCHIVE_BYTES) {
                        throw IOException(UiStrings.backup_archive_too_large)
                    }
                    output.write(buffer, 0, size)
                }
            }
        }
    }

    private const val BUFFER_SIZE = 8_192
    private const val MAX_ARCHIVE_BYTES = 64L * 1024 * 1024
}
