package li.gkd.app.data.subscription

import li.gkd.app.data.RawSubscription
import li.gkd.app.text.UiStrings
import li.gkd.app.util.FolderUtils
import li.gkd.db.LOCAL_HTTP_SUBS_ID
import li.gkd.db.LOCAL_SUBS_ID
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

object SubscriptionFileStore {
    fun load(id: Long): RawSubscription {
        val file = file(id)
        val source = when {
            existsOnDisk(file) -> file
            else -> legacyBackupFile(id).takeIf { existsOnDisk(it) }
        } ?: return when (id) {
            LOCAL_SUBS_ID -> RawSubscription(id = id, name = UiStrings.subscription_local, version = 0)
            LOCAL_HTTP_SUBS_ID -> RawSubscription(id = id, name = UiStrings.subscription_memory, version = 0)
            else -> error(UiStrings.subscription_file_missing)
        }
        source.requireRegularBody()
        val subscription = try {
            RawSubscription.parse(source.readText(), json5 = false)
        } catch (e: Exception) {
            throw Exception(UiStrings.subscription_file_parse_failed, e)
        }
        if (subscription.id != id) error(UiStrings.subscription_file_id_mismatch)
        return subscription
    }

    /** A legacy AtomicFile backup is readable only when the primary body is absent. */
    fun hasBody(id: Long): Boolean {
        val primary = file(id)
        val source = when {
            existsOnDisk(primary) -> primary
            else -> legacyBackupFile(id).takeIf { existsOnDisk(it) }
        } ?: return false
        source.requireRegularBody()
        return true
    }

    /** Read only a tiny bootstrap file; never load an arbitrary local rules file for detection. */
    internal fun readSmallBody(id: Long, maxBytes: Long): String? {
        val source = file(id)
        if (!Files.isRegularFile(source.toPath(), NOFOLLOW_LINKS) || source.length() !in 1..maxBytes) return null
        return try {
            source.readText()
        } catch (_: IOException) {
            // Cannot prove the body is a default placeholder; leave it untouched.
            null
        }
    }

    private fun file(id: Long): File = FolderUtils.subsFolder.resolve("$id.json")

    private fun legacyBackupFile(id: Long): File = FolderUtils.subsFolder.resolve("$id.json.bak")

    private fun existsOnDisk(file: File): Boolean = !Files.notExists(file.toPath(), NOFOLLOW_LINKS)

    private fun File.requireRegularBody() {
        if (!Files.isRegularFile(toPath(), NOFOLLOW_LINKS)) {
            throw IOException(UiStrings.subscription_file_parse_failed)
        }
    }
}
