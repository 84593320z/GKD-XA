package li.gkd.app.util

import android.app.Application
import li.gkd.app.UiStringResources
import li.gkd.app.data.settings.AiModel
import li.gkd.app.text.UiStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.SocketTimeoutException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN")
class AiRuleGeneratorLocaleTest {
    @Test
    fun modelDataRequiresStringIdsAndDoesNotLoseRowsWithMalformedOptionalFields() {
        val body = """{"data":[
            null,{}, {"id":null}, {"id":123}, {"id":"  "}, {"id":"a\nb"},
            {"id":" m ","display_name":null,"name":" Name ","context_length":-1,
             "context_window":{"max_input_tokens":4096},"supported_parameters":[{},"reasoning_effort"]},
            {"id":"m","name":"Duplicate"}, {"id":"n","display_name":{},"context_window":-2},
            {"id":"o","supports_reasoning":false,"capabilities":{"supports_reasoning":true}}
        ]}"""
        assertEquals(listOf(AiModel("m", "Name", 4096, true), AiModel("n"), AiModel("o", reasoning = false)),
            AiRuleGenerator.parseModels(body))
        assertTrue(AiRuleGenerator.parseModels("""{"data":[]}""").isEmpty())
        for (invalid in listOf("{", "[]", "{}", """{"data":{}}""", """{"data":[{"id":false}]}""",
            """{"data":[],"error":{"message":"private"}}""")) {
            assertTrue(invalid, runCatching { AiRuleGenerator.parseModels(invalid) }.isFailure)
        }
    }

    @Test
    fun typedHttpErrorsUseTheSameLocalizedClassificationInGenerationAndSetup() {
        UiStringResources.attach(RuntimeEnvironment.getApplication())
        for (locale in listOf("zh-rCN", "en-rUS")) {
            RuntimeEnvironment.setQualifiers(locale)
            for ((code, expected) in mapOf(
                401 to UiStrings.ai_more_auth_failed, 403 to UiStrings.ai_more_auth_failed,
                402 to UiStrings.ai_more_insufficient_balance, 404 to UiStrings.ai_more_endpoint_not_found,
                429 to UiStrings.ai_more_rate_limit, 503 to UiStrings.ai_more_provider_error,
                400 to UiStrings.ai_more_token_limit, 422 to UiStrings.ai_more_token_limit,
                418 to UiStrings.ai_more_connection_failed,
            )) {
                val failure = AiHttpFailure(code, tokenLimit = code == 400 || code == 422, thinking = false)
                assertEquals(expected, AiRuleGenerator.analyzeConnectionError(failure))
                assertEquals(expected, failure.localizedHint())
            }
        }
    }

    @Test
    fun transportDeadlineAndIdleTimeoutUseLocalizedTimeoutFeedback() {
        UiStringResources.attach(RuntimeEnvironment.getApplication())
        val failures = listOf(
            SocketTimeoutException("AI request deadline exceeded"),
            SocketTimeoutException("AI response idle timeout"),
            SocketTimeoutException("https://private.example/401?token=secret"),
        )
        for (locale in listOf("zh-rCN", "en-rUS")) {
            RuntimeEnvironment.setQualifiers(locale)
            for (failure in failures) {
                val detail = AiRuleGenerator.analyzeConnectionError(failure)
                assertEquals(UiStrings.ai_more_timeout, detail)
                val feedback = UiStrings.ai_more_task_failed(detail)
                assertFalse(feedback.contains("private.example"))
                assertFalse(feedback.contains("secret"))
            }
        }
    }

    @Test
    fun connectionErrorsFollowLocaleWithoutShowingProviderDetails() {
        UiStringResources.attach(RuntimeEnvironment.getApplication())
        val failure = IllegalStateException("请求过于频繁 https://private.example/?token=secret")
        fun feedback() = UiStrings.ai_more_task_failed(AiRuleGenerator.analyzeConnectionError(failure))

        assertEquals("AI 任务失败：请求太频繁被限流了，等一会儿再试。", feedback())
        assertEquals("AI 正在生成规则…", UiStrings.ai_more_generating)
        RuntimeEnvironment.setQualifiers("en-rUS")
        assertEquals("AI task failed: Too many requests. Wait a moment and try again.", feedback())
        assertEquals("AI is generating rules…", UiStrings.ai_more_generating)

        val cases = mapOf(
            "model_not_found" to UiStrings.ai_more_model_unavailable,
            "HTTP 401" to UiStrings.ai_more_auth_failed,
            "余额不足" to UiStrings.ai_more_insufficient_balance,
            "HTTP 429" to UiStrings.ai_more_rate_limit,
            "HTTP 404" to UiStrings.ai_more_endpoint_not_found,
            "max_tokens" to UiStrings.ai_more_token_limit,
            "连接超时" to UiStrings.ai_more_timeout,
            "UnknownHostException" to UiStrings.ai_more_host_unresolved,
            "SSL handshake" to UiStrings.ai_more_certificate_error,
            "HTTP 503" to UiStrings.ai_more_provider_error,
            "unrecognized failure" to UiStrings.ai_more_connection_failed,
        )
        for ((message, expected) in cases) {
            val cause = Exception("$message https://private.example/?token=secret")
            val detail = AiRuleGenerator.analyzeConnectionError(cause)
            assertEquals(message, expected, detail)
            assertFalse(detail.contains("private.example"))
            assertFalse(detail.contains("secret"))
        }

        RuntimeEnvironment.setQualifiers("fr-rFR")
        assertEquals("AI 任务失败：请求太频繁被限流了，等一会儿再试。", feedback())
    }
}
