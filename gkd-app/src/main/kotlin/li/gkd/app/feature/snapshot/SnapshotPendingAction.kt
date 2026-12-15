package li.gkd.app.feature.snapshot

import java.io.File

/** Keeps the archive until the requested action succeeds. */
internal suspend fun consumeSnapshotArchiveOnSuccess(
    archive: File,
    consume: suspend (File) -> Boolean,
    delete: suspend (File) -> Unit,
): Boolean {
    if (!consume(archive)) return false
    delete(archive)
    return true
}

/** Waits for a resumed activity before consuming the archive. */
internal suspend fun <T : Any> consumeSnapshotArchiveWhenResumed(
    archive: File,
    awaitResumed: suspend () -> T,
    consume: suspend (T, File) -> Boolean,
    delete: suspend (File) -> Unit,
): Boolean {
    val activity = awaitResumed()
    return consumeSnapshotArchiveOnSuccess(
        archive = archive,
        consume = { file -> consume(activity, file) },
        delete = delete,
    )
}
