package li.gkd.app.data.backup

import android.app.Application
import li.gkd.app.UiStringResources
import li.gkd.app.data.RawSubscription
import li.gkd.app.text.UiStrings
import li.gkd.app.ui.component.pendingSubscriptionName
import li.gkd.db.SubsItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN")
class BackupPreviewLocaleTest {
    @Test
    fun previewAndConsentUseTheCurrentLanguageWithoutExposingPrivateSettings() {
        UiStringResources.attach(RuntimeEnvironment.getApplication())
        val local = mapOf(
            "store.json" to """{"enableMatch":true,"customNotifText":"private-local","miuixBlurPreference":"AUTO"}""",
            "action_count.txt" to "42",
            "block_a11y_app_list.txt" to "com.private.one",
        )
        val imported = mapOf(
            "store.json" to """{"enableMatch":false,"customNotifText":"private-imported","miuixBlurPreference":"ENABLED","aiConfig":{"apiKey":"private-key"}}""",
            "action_count.txt" to "43",
            "block_a11y_app_list.txt" to "com.private.two",
        )
        fun preview() = BackupManager.importPreviewDisclosure(
            BackupImportPreview(
                subscriptionCount = 3,
                localSubscriptionCount = 2,
                updateUrlHosts = listOf("updates.example"),
                aiProviderHosts = listOf("ai.example"),
                importedAiEnabled = true,
                importedAiHasApiKey = true,
                localUpdateUrlHosts = emptyList(),
                localAiProviderHosts = emptyList(),
                localAiEnabled = false,
                localAiHasApiKey = false,
                aiConfigurationChanged = true,
                aiActiveProviderChanged = true,
                settingChanges = BackupManager.changedSettingsSummary(imported, local),
                subscriptionSwitchChanges = 1,
                prepared = PreparedBackup(null, imported, emptyList()),
            ),
        )

        val chinese = preview()
        assertTrue(chinese.contains("规则匹配开关：本机已开启 → 备份已关闭"))
        assertTrue(chinese.contains("界面模糊偏好：本机与备份不同"))
        assertTrue(BackupManager.aiImportConsentDisclosure.contains("选择“导入 AI 配置”"))

        RuntimeEnvironment.setQualifiers("en-rUS")
        val english = preview()
        assertTrue(english.contains("Subscriptions (device → backup): 2 → 3"))
        assertTrue(english.contains("None → updates.example"))
        assertTrue(english.contains("None → ai.example"))
        assertTrue(english.contains("API key (device → backup): Not configured → Configured"))
        assertTrue(english.contains("Rule matching (device → backup): On → Off"))
        assertTrue(english.contains("Action count (device → backup): 42 → 43"))
        assertTrue(english.contains("Accessibility allowlist (device → backup), number of apps: 1 → 1"))
        assertTrue(english.contains("Notification text differs"))
        assertFalse(english.any { it in '\u4e00'..'\u9fff' })
        assertFalse(english.contains("private"))
        assertFalse(chinese.contains("private"))
        val consent = BackupManager.aiImportConsentDisclosure
        assertTrue(consent.contains("“${UiStrings.backup_import_ai_confirm}”"))
        assertTrue(consent.contains("“${UiStrings.backup_import_ai_keep}”"))
        assertTrue(consent.contains("API keys, header values, and system prompts"))

        RuntimeEnvironment.setQualifiers("fr-rFR")
        assertEquals(chinese, preview())
    }

    @Test
    fun pendingCardAndDetailsUseTheCurrentLocaleAndSubscriptionId() {
        UiStringResources.attach(RuntimeEnvironment.getApplication())
        val row = SubsItem(id = 37, order = 0, updateUrl = "https://updates.example")
        val saved = row.recoveryPlaceholder()
        val legacy = RawSubscription(row.id, "恢复后重新刷新订阅", -1, updateUrl = row.updateUrl)
        assertEquals("待重新下载的订阅（id=37）", pendingSubscriptionName(row, saved))

        RuntimeEnvironment.setQualifiers("en-rUS")
        assertEquals("Subscription awaiting download (ID 37)", pendingSubscriptionName(row, saved))
        assertEquals(pendingSubscriptionName(row, saved), pendingSubscriptionName(row, legacy))
        assertNull(pendingSubscriptionName(row, null))
        assertNull(pendingSubscriptionName(row, RawSubscription(row.id, "Real", -1, updateUrl = row.updateUrl)))
    }
}
