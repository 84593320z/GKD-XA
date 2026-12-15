package li.gkd.app.data.backup

import org.junit.Assert.*
import org.junit.Test
import li.gkd.db.Snapshot

class BackupManagerDiagnosticsTest {
    @Test
    fun screenshotDirectoryIdsMatchDiagnosticSnapshotRowsInQueryOrder() {
        val selectedRows = listOf(
            Snapshot(900, "sample.app", null, 1, 1, false, capturedAt = 150),
            Snapshot(50, "sample.app", null, 1, 1, false, capturedAt = 150),
        )

        assertEquals(listOf(900L, 50L), diagnosticSnapshotDirectoryIds(selectedRows))
    }

    @Test
    fun snapshotRowsAreSelectedOnlyAfterDiagnosticPageAdmission() {
        val temp = java.nio.file.Files.createTempDirectory("diagnostic-page-admission").toFile()
        try {
            val rows = listOf(Snapshot(900, "sample.app", null, 1, 1, false, capturedAt = 150))
            val includedIds = mutableListOf<Long>()
            val includedPage = temp.resolve("included/snapshot-0.json")
            val included = writeDiagnosticPage(
                target = includedPage,
                budget = DiagnosticBudget(),
                json = kotlinx.serialization.json.Json,
                rows = rows,
            ) { includedRows -> includedIds.addAll(diagnosticSnapshotDirectoryIds(includedRows)) }
            assertTrue(included)
            assertEquals(listOf(900L), includedIds)
            assertTrue(includedPage.isFile)

            val omittedIds = mutableListOf<Long>()
            val omittedPage = temp.resolve("omitted/snapshot-0.json")
            val admitted = writeDiagnosticPage(
                target = omittedPage,
                budget = DiagnosticBudget(maxTextBytes = 1, maxTotalBytes = 1),
                json = kotlinx.serialization.json.Json,
                rows = rows,
            ) { omittedRows -> omittedIds.addAll(diagnosticSnapshotDirectoryIds(omittedRows)) }
            assertFalse(admitted)
            assertTrue(omittedIds.isEmpty())
            assertFalse(omittedPage.exists())
        } finally {
            temp.deleteRecursively()
        }
    }
}
