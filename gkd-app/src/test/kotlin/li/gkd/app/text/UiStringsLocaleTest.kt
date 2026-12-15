package li.gkd.app.text

import android.app.Application
import li.gkd.app.R
import li.gkd.app.UiStringResources
import li.gkd.app.data.RuleStatus
import li.gkd.app.data.subscription.SubscriptionHttpsUpgradeException
import li.gkd.app.data.subscription.SubscriptionResult
import li.gkd.app.data.subscription.sanitizeSubscriptionError
import li.gkd.app.domain.rule.CategorySetting
import li.gkd.app.domain.rule.RuleEnableSource
import li.gkd.app.domain.rule.RuleSetting
import li.gkd.app.feature.settings.ai.AiProviderDraft
import li.gkd.app.ui.share.MissingSubscriptionException
import li.gkd.app.ui.share.message
import li.gkd.app.ui.share.safeUiErrorMessage
import li.gkd.app.util.ActionTipLiveDurationOption
import li.gkd.app.util.AiProtocolOption
import li.gkd.app.util.AutomatorModeOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import priv.kit.ui.R as PrivUiR
import java.util.Formattable

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN")
class UiStringsLocaleTest {
    @Test
    fun cachedSubscriptionFailuresFollowLocaleWithoutAnotherRequest() {
        UiStringResources.attach(RuntimeEnvironment.getApplication())
        val dns = java.net.UnknownHostException("private.example")
        val failed = sanitizeSubscriptionError(dns)
        val upgrade = sanitizeSubscriptionError(SubscriptionHttpsUpgradeException(dns))
        val result = SubscriptionResult.Failure(SubscriptionResult.FailureReason.Download, cause = failed)
        val missing = MissingSubscriptionException(7L)
        val denied = SubscriptionResult.Failure(SubscriptionResult.FailureReason.Save,
            cause = sanitizeSubscriptionError(java.nio.file.AccessDeniedException("/private/path")))
        for ((locale, hint) in listOf(
            "zh-rCN" to "无法解析订阅源域名",
            "en-rUS" to "Could not resolve the subscription host",
            "zh-rCN" to "无法解析订阅源域名",
        )) {
            RuntimeEnvironment.setQualifiers(locale)
            assertEquals(hint, safeUiErrorMessage(failed))
            assertEquals(UiStrings.subscription_https_upgrade_failed(hint), safeUiErrorMessage(upgrade))
            assertEquals(UiStrings.subscription_file_download_failed + "\n" + hint, result.message)
            assertEquals(UiStrings.subscription_file_save_failed + "\n" + UiStrings.exception_permission_denied, denied.message)
            assertEquals(UiStrings.subscription_missing_id(7L), safeUiErrorMessage(missing))
        }
    }

    @Test
    fun scopedStringsUseEnglishAndFallBackToChinese() {
        val app = RuntimeEnvironment.getApplication()
        UiStringResources.attach(app)
        val duration = ActionTipLiveDurationOption.resolve(3)
        val draft = AiProviderDraft.new("openai")
        val protocol = AiProtocolOption.OpenAI
        val mode = AutomatorModeOption.A11yMode

        assertEquals("设置", app.getString(R.string.settings_title))
        assertEquals("特权服务", app.getString(PrivUiR.string.priv_ui_title))
        assertEquals("3 秒", duration.label)
        assertEquals("请填写 API 地址", draft.validationError())
        assertEquals("OpenAI 兼容", protocol.newTitle)
        assertEquals("无障碍", mode.label)
        assertEquals("已保存 2 个模型", UiStrings.ai_model_saved_count(2))
        assertEquals("使用说明", app.getString(R.string.ai_help_title))

        RuntimeEnvironment.setQualifiers("en-rUS")
        assertEquals("Settings", app.getString(R.string.settings_title))
        assertEquals("Unnamed", app.getString(R.string.ai_provider_unnamed))
        assertEquals("Privileged service", app.getString(PrivUiR.string.priv_ui_title))
        assertEquals("3 s", duration.label)
        assertEquals("Enter the API URL", draft.validationError())
        assertEquals("OpenAI-compatible", protocol.newTitle)
        assertEquals("OpenAI-compatible", protocol.label)
        assertEquals("Accessibility", mode.label)
        assertEquals("Models saved: 2", UiStrings.ai_model_saved_count(2))
        assertEquals("Matches: 1 of 2 models", UiStrings.ai_model_matched_count(1, 2))
        assertEquals("Configured providers: 2", UiStrings.ai_provider_configured_count(2))
        assertEquals("User guide", app.getString(R.string.ai_help_title))
        assertEquals("Models fetched and merged: 2", UiStrings.ai_model_fetch_success(2))
        assertEquals("Remove “50% <test>”? Its model list will also be deleted.", UiStrings.ai_provider_remove_confirmation("50% <test>"))
        assertTrue(UiStrings.action_toast_template_help.contains("\${1}/\${2}/\${3}"))
        assertTrue(UiStrings.notification_template_help.contains("\${i}"))

        RuntimeEnvironment.setQualifiers("fr-rFR")
        assertEquals("设置", app.getString(R.string.settings_title))
        assertEquals("未命名", app.getString(R.string.ai_provider_unnamed))
        assertEquals("特权服务", app.getString(PrivUiR.string.priv_ui_title))
        assertEquals("3 秒", duration.label)
        assertEquals("请填写 API 地址", draft.validationError())
        assertEquals("OpenAI 兼容", protocol.label)
        assertEquals("无障碍", mode.label)
        assertEquals("使用说明", app.getString(R.string.ai_help_title))
    }

    @Test
    fun ruleLabelsAndDescriptionsFollowTheActiveLocale() {
        UiStringResources.attach(RuntimeEnvironment.getApplication())
        val setting = RuleSetting.Enabled
        val source = RuleEnableSource.GroupDefault
        val category = CategorySetting.FollowSubscription
        val status = RuleStatus.Status4
        assertEquals("手动开启", setting.label)
        assertEquals("规则组默认", source.label)
        assertEquals("跟随订阅", category.label)
        val originalDetails = category.description
        val originalStatus = status.name
        RuntimeEnvironment.setQualifiers("en-rUS")
        assertEquals("Manually enabled", setting.label)
        assertEquals("Rule group default", source.label)
        assertEquals("Follow subscription", category.label)
        assertTrue(originalDetails != category.description)
        assertTrue(originalStatus != status.name)
        assertEquals("; ", UiStrings.message_separator)
    }

    @Test
    fun existingAccessorsFollowConfigurationChangesAfterOneAttach() {
        UiStringResources.attach(RuntimeEnvironment.getApplication())
        // %s delegates to Formattable, exposing the locale actually used by Resources.getString.
        val language = Formattable { formatter, _, _, _ ->
            formatter.out().append(formatter.locale().language)
        }
        assertEquals("取消", UiStrings.action_cancel)
        assertEquals("已存在同名「zh」规则", UiStrings.rule_name_duplicate(language))

        RuntimeEnvironment.setQualifiers("en-rUS")
        assertEquals("Cancel", UiStrings.action_cancel)
        assertEquals("A rule named “en” already exists", UiStrings.rule_name_duplicate(language))
        assertEquals("A rule named “50% <x>” already exists", UiStrings.rule_name_duplicate("50% <x>"))

        RuntimeEnvironment.setQualifiers("fr-rFR")
        // There is no French catalog. The fallback pattern still formats arguments in French.
        assertEquals("已存在同名「fr」规则", UiStrings.rule_name_duplicate(language))

        RuntimeEnvironment.setQualifiers("zh-rCN")
        assertEquals("取消", UiStrings.action_cancel)
    }
}
