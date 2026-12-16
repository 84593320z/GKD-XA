package li.gkd.app.data.backup

import android.app.Application
import android.content.ContextWrapper
import android.net.Uri
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import li.gkd.app.App
import li.gkd.app.UiStringResources
import li.gkd.app.data.settings.decodeBackupAppList
import li.gkd.app.store.AppStore
import li.gkd.app.util.FolderUtils
import li.gkd.db.Db
import li.gkd.db.initialize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(
    application = Application::class,
    qualifiers = "zh-rCN",
    instrumentedPackages = ["li.gkd.app.testisolated.importpolicy"],
)
class BackupImportPolicyTest {
    @Before
    fun attachResources() {
        UiStringResources.attach(RuntimeEnvironment.getApplication())
    }

    @Test
    fun sharedImportPathCannotApplyWithoutPrimaryConsent() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        // Provide the real resolver without racing App.onCreate's asynchronous Db.initialize.
        ContextWrapper::class.java.getDeclaredField("mBase").apply { isAccessible = true }
            .set(App(), context.baseContext)
        val storageRoot = context.filesDir
        ReflectionHelpers.setStaticField(FolderUtils::class.java, "storageRoot", storageRoot)
        FolderUtils.initializeStorage()
        assertTrue(FolderUtils.subsFolder.toPath().startsWith(storageRoot.toPath()))
        Db.initialize(context, FolderUtils.dbFolder.resolve("gkd.db").absolutePath)
        AppStore.recoverInterruptedRestore()
        // Open the process-wide Room instance here, before BackupManager uses the same Db singleton.
        val databaseBefore = Db.withTransaction { Db.subscriptionConfigStore.capture() }
        val subscriptionId = 9_876_543_210L
        val recoveryId = subscriptionId + 1
        val subscriptionFilesBefore = snapshotSubscriptionFiles()
        val subscriptionFile = FolderUtils.subsFolder.resolve("$subscriptionId.json")
        val subscriptionBefore = subscriptionFile.takeIf { it.exists() }?.readBytes()?.toList()
        val archiveStore = """{"aiEnable":true,"aiConfig":{"apiUrl":"https://preview-only.example/v1","apiKey":"preview-secret"},"enableMatch":false}"""
        val archiveBytes = ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                fun writeEntry(name: String, text: String) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(text.toByteArray())
                    zip.closeEntry()
                }
                writeEntry("store/store.json", archiveStore)
                writeEntry("db.json", """{"formatVersion":2,"subsItems":[{"id":$subscriptionId,"ctime":1,"mtime":1,"order":0},{"id":$recoveryId,"ctime":1,"mtime":1,"order":1,"updateUrl":"https://recovery-preview.example/archive?private=hidden-value"}]}""")
                writeEntry("subscription/$subscriptionId.json", """{"id":$subscriptionId,"name":"Preview only","version":1,"updateUrl":"https://subscription-preview.example/data.json"}""")
            }
        }.toByteArray()
        val uri = Uri.parse("content://backup-test/import.zip")
        fun registerArchiveInput() {
            Shadows.shadowOf(context.contentResolver).registerInputStream(uri, ByteArrayInputStream(archiveBytes))
        }
        registerArchiveInput()
        val before = AppStore.exportBackupEntries()
        assertFalse("the preview fixture must differ from the installed settings", before["store.json"] == archiveStore)

        val preview = BackupManager.prepareImport(uri)
        var aiConsentAsked = false
        var applyStarted = false
        // importWithConsent calls prepareImport again, so provide a fresh one-shot stream.
        registerArchiveInput()
        val denied = BackupManager.importWithConsent(
            uri = uri,
            confirmImport = { false },
            confirmAi = { aiConsentAsked = true; true },
            beforeApply = { applyStarted = true },
        )
        assertNull(denied)
        assertFalse(aiConsentAsked)
        assertFalse(applyStarted)

        assertEquals(2, preview.subscriptionCount)
        assertEquals(listOf(subscriptionId, recoveryId), preview.prepared.dbData?.subsItems?.map { it.id })
        assertEquals(subscriptionId, preview.prepared.subscriptions.single().id)
        assertEquals(listOf("recovery-preview.example", "subscription-preview.example"), preview.updateUrlHosts)
        assertEquals(listOf("preview-only.example"), preview.aiProviderHosts)
        assertTrue(preview.importedAiEnabled)
        assertTrue(preview.importedAiHasApiKey)
        val disclosure = BackupManager.importPreviewDisclosure(preview)
        assertTrue(disclosure.contains("订阅数量（本机 → 备份）："))
        assertTrue(disclosure.contains("subscription-preview.example"))
        assertTrue(disclosure.contains("recovery-preview.example"))
        assertFalse(disclosure.contains("hidden-value"))
        assertTrue(disclosure.contains("规则匹配开关"))
        assertTrue(disclosure.contains("API Key（本机 → 备份）"))
        assertFalse(disclosure.contains("API_KEY_cqzmmpgc"))
        assertFalse(disclosure.contains("https://preview-only.example"))
        assertEquals(before, AppStore.exportBackupEntries())
        assertEquals(databaseBefore, Db.withTransaction { Db.subscriptionConfigStore.capture() })
        assertFalse(FolderUtils.subsFolder.resolve("$recoveryId.json").exists())
        assertEquals(subscriptionBefore != null, subscriptionFile.exists())
        if (subscriptionBefore != null) {
            assertEquals(subscriptionBefore, subscriptionFile.readBytes().toList())
        }

        val rejectedArchives = listOf(
            "diagnostic" to zipBytes(
                "diagnostic-export.txt" to "this text is deliberately not inspected",
                "diagnostics/action_log-0.json" to "{}",
                "db.json" to "{\"formatVersion\":2}",
                "store/store.json" to "{\"enableMatch\":false}",
                "subscription/$recoveryId.json" to """{"id":$recoveryId,"name":"Diagnostic","version":1}""",
            ),
            "normalized-diagnostic-marker" to zipBytes(
                "foo/../diagnostic-export.txt" to "path normalization must find this marker",
                "store/store.json" to "{\"enableMatch\":false}",
            ),
            "plus-log" to zipBytes(
                "db/gkd.db" to "not inspected",
                "metadata/gkd.json" to "not inspected",
                "log/gkd-20261216.log" to "not inspected",
                "store/store.json" to "{\"enableMatch\":false}",
            ),
        )
        rejectedArchives.forEachIndexed { index, (kind, bytes) ->
            val rejectedUri = Uri.parse("content://backup-test/non-backup-$index.zip")
            fun registerArchiveInput() {
                Shadows.shadowOf(context.contentResolver)
                    .registerInputStream(rejectedUri, ByteArrayInputStream(bytes))
            }

            registerArchiveInput()
            var previewRejected = false
            try {
                BackupManager.prepareImport(rejectedUri)
            } catch (_: IllegalArgumentException) {
                previewRejected = true
            }
            assertTrue("$kind archive must be rejected before preview", previewRejected)

            registerArchiveInput()
            var importPrompted = false
            var aiPrompted = false
            var applyStarted = false
            var importRejected = false
            try {
                BackupManager.importWithConsent(
                    uri = rejectedUri,
                    confirmImport = { importPrompted = true; true },
                    confirmAi = { aiPrompted = true; true },
                    beforeApply = { applyStarted = true },
                )
            } catch (_: IllegalArgumentException) {
                importRejected = true
            }
            assertTrue("$kind archive must be rejected on the confirmation path", importRejected)
            assertFalse(importPrompted)
            assertFalse(aiPrompted)
            assertFalse(applyStarted)
            assertEquals(before, AppStore.exportBackupEntries())
            assertEquals(databaseBefore, Db.withTransaction { Db.subscriptionConfigStore.capture() })
            assertEquals(subscriptionFilesBefore, snapshotSubscriptionFiles())
        }

        val noDatabaseArchives = listOf(
            "store-only" to zipBytes(
                "store/store.json" to """{"enableMatch":false}""",
            ),
            "empty" to zipBytes(),
            "directory-db-marker" to zipBytes(
                "db.json/" to "",
                "store/store.json" to """{"enableMatch":false}""",
            ),
            "case-variant-db-marker" to zipBytes(
                "DB.JSON" to "{}",
                "store/store.json" to """{"enableMatch":false}""",
            ),
            "directory-subscription-body" to zipBytes(
                "subscription/123.json/" to "",
            ),
        )
        noDatabaseArchives.forEachIndexed { index, (kind, bytes) ->
            val noDatabaseUri = Uri.parse("content://backup-test/no-database-$index.zip")
            Shadows.shadowOf(context.contentResolver)
                .registerInputStream(noDatabaseUri, ByteArrayInputStream(bytes))
            var previewRejected = false
            try {
                BackupManager.prepareImport(noDatabaseUri)
            } catch (_: IllegalArgumentException) {
                previewRejected = true
            }
            assertTrue("$kind archive without database metadata must be rejected", previewRejected)
            assertEquals(before, AppStore.exportBackupEntries())
            assertEquals(databaseBefore, Db.withTransaction { Db.subscriptionConfigStore.capture() })
            assertEquals(subscriptionFilesBefore, snapshotSubscriptionFiles())
        }

        // The existing legacy-v1 and v2 backup formats remain importable.
        val legacyV1Uri = Uri.parse("content://backup-test/legacy-v1.zip")
        val legacyV1Bytes = zipBytes(
            "db.json" to """{"subsItems":[],"subsConfigs":[],"appConfigs":[],"categoryConfigs":[]}""",
        )
        Shadows.shadowOf(context.contentResolver)
            .registerInputStream(legacyV1Uri, ByteArrayInputStream(legacyV1Bytes))
        val legacyV1Preview = BackupManager.prepareImport(legacyV1Uri)
        assertNotNull(legacyV1Preview.prepared.dbData)
        assertTrue(legacyV1Preview.prepared.subscriptions.isEmpty())

        // A subscription-body-only partial backup is also supported and must not be rejected
        // merely because it has no db.json.
        val partialUri = Uri.parse("content://backup-test/partial-body.zip")
        val partialBytes = zipBytes(
            "subscription/$recoveryId.json" to """{"id":$recoveryId,"name":"Partial body","version":1,"updateUrl":"https://partial.example/data.json"}""",
        )
        Shadows.shadowOf(context.contentResolver)
            .registerInputStream(partialUri, ByteArrayInputStream(partialBytes))
        val partialPreview = BackupManager.prepareImport(partialUri)
        assertNull(partialPreview.prepared.dbData)
        assertEquals(listOf(recoveryId), partialPreview.prepared.subscriptions.map { it.id })
        assertEquals(before, AppStore.exportBackupEntries())
        assertEquals(databaseBefore, Db.withTransaction { Db.subscriptionConfigStore.capture() })
        assertEquals(subscriptionFilesBefore, snapshotSubscriptionFiles())
    }

    private fun zipBytes(vararg entries: Pair<String, String>): ByteArray =
        ByteArrayOutputStream().also { output ->
            ZipOutputStream(output).use { zip ->
                entries.forEach { (name, text) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(text.toByteArray())
                    zip.closeEntry()
                }
            }
        }.toByteArray()

    private fun snapshotSubscriptionFiles(): Map<String, List<Byte>> {
        val root = FolderUtils.subsFolder
        return root.walkTopDown().filter { it.isFile }
            .associate { it.relativeTo(root).invariantSeparatorsPath to it.readBytes().toList() }
    }

    @Test
    fun previewDiffDisclosesSafeLabelsAndFullAiClasses() {
        val local = mapOf("store.json" to """{"enableMatch":true,"customNotifText":"local-private-text","aiEnable":false,"aiConfig":{"apiUrl":"https://local-private.example","apiKey":"local-private-key"}}""")
        val imported = mapOf("store.json" to """{"enableMatch":false,"customNotifText":"backup-private-text","aiEnable":true,"aiConfig":{"apiUrl":"https://backup-private.example","apiKey":"backup-private-key"}}""")
        val summary = BackupManager.changedSettingsSummary(imported, local).joinToString("\n")
        assertTrue(summary.contains("规则匹配开关：本机已开启 → 备份已关闭"))
        assertTrue(summary.contains("通知文本：本机与备份不同"))
        assertFalse(summary.contains("private-text"))
        assertFalse(summary.contains("API_KEY_"))
        assertFalse(summary.contains("private.example"))
        val aiDisclosure = BackupManager.aiImportConsentDisclosure
        listOf("AI 启用开关", "服务商名称", "协议与端点模式", "自定义请求头名称和值", "模型目录", "系统提示词", "temperature", "top-p", "最大 tokens", "Anthropic API 版本", "思考参数拒绝状态").forEach {
            assertTrue("missing AI disclosure: $it", aiDisclosure.contains(it))
        }
    }

    @Test
    fun backupAppListParserUsesRestoreNormalization() {
        assertEquals(
            setOf("com.private.alpha", "com.private.beta"),
            decodeBackupAppList(" # backup note \n com.private.beta \ncom.private.alpha\n"),
        )
    }

    @Test
    fun previewDiffSummarizesSuppliedNonAiFilesSemanticallyAndRedactsAppIds() {
        val local = mapOf(
            "action_count.txt" to "42",
            "block_match_app_list.txt" to "com.private.alpha\ncom.private.beta",
            "block_a11y_app_list.txt" to "com.private.alpha",
            "a11y_scope_app_list.txt" to "com.private.scope",
        )
        val imported = mapOf(
            "action_count.txt" to " 43 \n",
            "block_match_app_list.txt" to "# saved list\ncom.private.beta\n\n com.private.alpha ",
            "block_a11y_app_list.txt" to "com.private.beta",
            "a11y_scope_app_list.txt" to "com.private.scope\ncom.private.other",
        )
        val summary = BackupManager.changedSettingsSummary(imported, local).joinToString("\n")

        assertTrue(summary.contains("操作计数：本机42 → 备份43"))
        assertFalse(summary.contains("匹配拦截应用列表"))
        assertTrue(summary.contains("无障碍拦截应用列表：本机1 项 → 备份1 项（内容有变化）"))
        assertTrue(summary.contains("无障碍范围应用列表：本机1 项 → 备份2 项（内容有变化）"))
        assertFalse(summary.contains("com.private."))
    }

    @Test
    fun previewDiffTreatsActionCountTextAsTheRestoredNumber() {
        val summary = BackupManager.changedSettingsSummary(
            importedEntries = mapOf("action_count.txt" to " 042 "),
            localEntries = mapOf("action_count.txt" to "42"),
        )

        assertTrue(summary.isEmpty())
    }

    @Test
    fun previewDiffReportsAnExplicitlySuppliedEmptyAppList() {
        val summary = BackupManager.changedSettingsSummary(
            importedEntries = mapOf("block_a11y_app_list.txt" to ""),
            localEntries = mapOf("block_a11y_app_list.txt" to "com.private.alpha"),
        )

        assertEquals(
            listOf("无障碍拦截应用列表：本机1 项 → 备份0 项（内容有变化）"),
            summary,
        )
        assertFalse(summary.single().contains("com.private."))
    }

    @Test
    fun previewDiffOmitsNonAiFilesThatTheArchiveDoesNotSupply() {
        val local = mapOf(
            "store.json" to """{"enableMatch":true}""",
            "action_count.txt" to "42",
            "block_match_app_list.txt" to "com.private.alpha",
            "block_a11y_app_list.txt" to "com.private.alpha",
            "a11y_scope_app_list.txt" to "com.private.alpha",
        )
        val imported = mapOf("store.json" to """{"enableMatch":true}""")

        assertTrue(BackupManager.changedSettingsSummary(imported, local).isEmpty())
    }

    @Test
    fun secondConsentDefaultsToPreservingLocalAiSettingsAndOtherBackupSettings() {
        val imported = mapOf("store.json" to """{"aiEnable":true,"aiConfig":{"apiUrl":"https://backup.example/v1","apiKey":"backup-secret"},"aiProviders":[{"id":"backup","apiUrl":"https://backup.example/v1","apiKey":"backup-secret"}],"aiActiveProviderId":"backup","enableMatch":false}""")
        val local = mapOf("store.json" to """{"aiEnable":false,"aiConfig":{"apiUrl":"https://local.example/v1","apiKey":"local-secret"},"aiProviders":[{"id":"local","apiUrl":"https://local.example/v1","apiKey":"local-secret"}],"aiActiveProviderId":"local","enableMatch":true}""")

        val actual = Json.parseToJsonElement(BackupManager.selectImportStoreEntries(imported, local).getValue("store.json")).jsonObject
        val expectedLocal = Json.parseToJsonElement(local.getValue("store.json")).jsonObject
        assertEquals(expectedLocal["aiEnable"], actual["aiEnable"])
        assertEquals(expectedLocal["aiConfig"], actual["aiConfig"])
        assertEquals(expectedLocal["aiProviders"], actual["aiProviders"])
        assertEquals(expectedLocal["aiActiveProviderId"], actual["aiActiveProviderId"])
        assertEquals(false, actual.getValue("enableMatch").toString().toBoolean())
    }

    @Test
    fun explicitOptInUsesAllImportedAiSettings() {
        val imported = mapOf("store.json" to """{"aiEnable":true,"aiConfig":{"apiUrl":"https://backup.example","apiKey":"backup-secret"},"aiProviders":[{"id":"backup"}],"aiActiveProviderId":"backup"}""")
        val local = mapOf("store.json" to """{"aiEnable":false,"aiActiveProviderId":"local"}""")

        assertEquals(imported, BackupManager.selectImportStoreEntries(imported, local, includeAi = true))
    }

    @Test
    fun missingLocalAiKeysRemoveUnconsentedBackupCredentials() {
        val imported = mapOf("store.json" to """{"aiEnable":true,"aiConfig":{"apiKey":"secret"},"enableMatch":false}""")
        val local = mapOf("store.json" to """{"enableMatch":true}""")
        val result = Json.parseToJsonElement(BackupManager.selectImportStoreEntries(imported, local, includeAi = false).getValue("store.json")).jsonObject

        assertFalse("aiEnable" in result)
        assertFalse("aiConfig" in result)
        assertTrue("enableMatch" in result)
    }

    @Test
    fun hiddenApiExemptionsAreSkippedOnlyForExactRobolectricFingerprint() {
        assertFalse(li.gkd.app.shouldApplyHiddenApiExemptions("robolectric"))
        assertTrue(li.gkd.app.shouldApplyHiddenApiExemptions("robolectric/custom"))
        assertTrue(li.gkd.app.shouldApplyHiddenApiExemptions("google/sdk_gphone64_x86_64:14/UP1A.231005.007/1234567"))
    }
}
