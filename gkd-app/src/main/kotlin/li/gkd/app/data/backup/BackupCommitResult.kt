package li.gkd.app.data.backup

import li.gkd.db.SubsItem

/** The mutation has committed; refreshError must not be presented as a rolled-back import. */
data class BackupCommitResult<T>(val value: T, val refreshError: Throwable? = null)

data class BackupImportResult(
    val skippedCount: Int,
    val conflictingSubscriptions: List<String> = emptyList(),
    val refreshError: Throwable? = null,
    internal val pendingRefreshItems: List<SubsItem> = emptyList(),
)
