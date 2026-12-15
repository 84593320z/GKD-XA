package li.gkd.app.feature.settings.ai

import java.io.IOException
import java.net.UnknownHostException
import li.gkd.app.text.UiStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiProviderErrorMessageTest {
    @Test
    fun failureMessagesUseSafeLocalizedTextWithActionContext() {
        val unknown = aiProviderFailureFeedback(UiStrings.ai_provider_connection_failed, IllegalStateException("api_key=secret"))
        assertTrue(unknown.isError)
        assertEquals("${UiStrings.ai_provider_connection_failed}：${UiStrings.exception_unknown}", unknown.text)
        assertFalse(unknown.text.contains("api_key"))

        val network = aiProviderFailureFeedback(
            UiStrings.ai_provider_models_fetch_failed,
            IOException("https://private.example?token=secret", UnknownHostException("private.example")),
        )
        assertTrue(network.isError)
        assertEquals("${UiStrings.ai_provider_models_fetch_failed}：${UiStrings.exception_network_failure}", network.text)
        assertFalse(network.text.contains("private.example"))
        assertFalse(network.text.contains("secret"))
    }
}
