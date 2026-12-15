package li.gkd.app

import li.gkd.app.data.backup.BackupImportResult
import li.gkd.app.text.UiStrings
import li.gkd.db.SubsItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupImportResultMessageTest {
    @Test
    fun conflictsIncludeTotalAndNamesEvenWhenRefreshFails() {
        assertEquals(
            "导入成功\n已保留 1 个同 ID 的现有订阅\n已跳过 2 条所属订阅已不存在的配置\nsub-1",
            backupImportResultMessage(
                BackupImportResult(skippedCount = 2, conflictingSubscriptions = listOf("sub-1")),
            ),
        )
        assertEquals(
            "备份已导入，但刷新失败，请重启应用\n已保留 2 个同 ID 的现有订阅\n已跳过 3 条所属订阅已不存在的配置\nsub-1, id=7",
            backupImportResultMessage(
                BackupImportResult(
                    skippedCount = 3,
                    conflictingSubscriptions = listOf("sub-1", "id=7"),
                    refreshError = IllegalStateException(),
                ),
            ),
        )
    }

    @Test
    fun partialDownloadReportsCommittedImportAndManualRetry() {
        val result = BackupImportResult(
            skippedCount = 2,
            conflictingSubscriptions = listOf("Existing"),
            pendingRefreshItems = listOf(SubsItem(id = 7, order = 0)),
        )
        assertEquals(
            "导入成功\n已保留 1 个同 ID 的现有订阅\n已跳过 2 条所属订阅已不存在的配置\n1 个订阅的正文仍待下载，可在订阅管理中刷新重试\nExisting",
            backupImportResultMessage(result),
        )
    }

    @Test
    fun countsStayVisibleBeforeLongOrRepeatedNames() {
        val names = List(20) { "A\n" + "x".repeat(500) }
        val message = backupImportResultMessage(BackupImportResult(0, names))
        assertEquals(UiStrings.backup_import_conflict_count(20), message.lines()[1])
        assertEquals(3, message.lines().size)
        assertTrue(message.endsWith("…"))
        assertFalse(message.contains("x".repeat(100)))
        assertTrue(message.length < 400)
    }

    @Test
    fun skippedOnlyResultRetainsTheExistingFullSuccessMessage() {
        assertEquals(
            "导入成功，已跳过 2 条所属订阅已不存在的配置",
            backupImportResultMessage(BackupImportResult(skippedCount = 2)),
        )
    }
}
