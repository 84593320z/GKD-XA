package li.gkd.app.data.backup

import java.nio.file.Files
import li.gkd.db.SubsItem
import li.gkd.db.SubscriptionConfigSnapshot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class BackupManagerDiagnosticsExportTest {
    @Test
    fun diagnosticDbJsonRedactsUpdateUrlButNormalBackupRetainsIt() {
        val rawUrl = "https://diag-user:diag-password@example.test/subscription?branch=stable&access_token=diag-token"
        val snapshot = SubscriptionConfigSnapshot(
            subsItems = listOf(SubsItem(id = 23, order = 0, updateUrl = rawUrl)),
        )
        val directory = Files.createTempDirectory("diagnostic-update-url-export").toFile()
        try {
            val dbJson = directory.resolve("db.json")
            assertTrue(writeDiagnosticDatabaseSnapshot(dbJson, DiagnosticBudget(), Json, snapshot))

            val exportedUrl = Json.parseToJsonElement(dbJson.readText()).jsonObject
                .getValue("subsItems").jsonArray.single()
                .jsonObject.getValue("updateUrl").jsonPrimitive.content
            assertTrue(exportedUrl.startsWith("https://example.test/subscription"))
            assertFalse(exportedUrl.contains("diag-user"))
            assertFalse(exportedUrl.contains("diag-password"))
            assertFalse(exportedUrl.contains("?"))
            assertFalse(exportedUrl.contains("branch=stable"))
            assertFalse(exportedUrl.contains("diag-token"))

            val backup = BackupFormat.decode(BackupFormat.encode(BackupDatabaseData.fromSnapshot(snapshot)))
            assertEquals(rawUrl, backup.subsItems.single().updateUrl)
            assertEquals(rawUrl, snapshot.subsItems.single().updateUrl)
        } finally {
            directory.deleteRecursively()
        }
    }
}
