package li.gkd.app.data

import li.gkd.app.data.snapshot.SnapshotRepository
import li.gkd.app.util.format
import li.gkd.db.Snapshot

val Snapshot.screenshotFile
    get() = SnapshotRepository.screenshotFile(id)

val Snapshot.date: String
    get() = (capturedAt ?: id).format("MM-dd HH:mm:ss")
