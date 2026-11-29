package li.gkd.app.data.subscription

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test

class SubscriptionUrlPolicyTest {
    @Test fun secureFeedCannotDowngradeUpdateOrCheckUrlToHttp() {
        assertNull(SubscriptionUrlPolicy.resolveUpdateUrl("https://rules.example/subs.json", "http://rules.example/subs.json"))
        assertNull(SubscriptionUrlPolicy.resolveUpdateUrl("https://rules.example/subs.json", "not a URL"))
        assertNull(SubscriptionUrlPolicy.resolveCheckUrl("https://rules.example/subs.json", null, "http://rules.example/version.json"))
        assertEquals(
            "https://cdn.example/version.json",
            SubscriptionUrlPolicy.resolveCheckUrl("https://rules.example/subs.json", "https://cdn.example/subs.json", "version.json"),
        )
    }

    @Test fun invalidMetadataFallsBackToTrustedConfiguredUrlWithoutUsingItsCheckUrl() {
        val configured = "https://rules.example/subs.json"
        val downgrade = "http://rules.example/update.json"
        assertEquals(configured, SubscriptionUrlPolicy.resolveRefreshUrl(configured, downgrade))
        assertEquals(configured, SubscriptionUrlPolicy.resolveRefreshUrl(configured, "invalid URL"))
        assertEquals("https://rules.example/update.json", SubscriptionUrlPolicy.resolveRefreshUrl(configured, "update.json"))
        assertNull(SubscriptionUrlPolicy.resolveCheckUrl(configured, downgrade, "version.json"))
        assertNull(SubscriptionUrlPolicy.resolveRefreshUrl("invalid URL", configured))
    }

    @Test fun explicitlyConfiguredHttpSubscriptionMayContinueUsingHttp() {
        assertEquals(
            "http://nas.local/v2.json",
            SubscriptionUrlPolicy.resolveUpdateUrl("http://nas.local/subs.json", "v2.json"),
        )
        assertEquals(
            "http://nas.local/version.json",
            SubscriptionUrlPolicy.resolveCheckUrl("http://nas.local/subs.json", null, "version.json"),
        )
        assertNotNull(SubscriptionUrlPolicy.resolveUpdateUrl("http://nas.local/subs.json", null))
    }

    @Test fun rejectsUnsupportedSchemesCredentialsAndMalformedBase() {
        assertNull(SubscriptionUrlPolicy.resolveUpdateUrl("https://rules.example/subs.json", "file:///etc/passwd"))
        assertNull(SubscriptionUrlPolicy.resolveUpdateUrl("https://rules.example/subs.json", "http://user:pass@rules.example/subs.json"))
        assertNull(SubscriptionUrlPolicy.resolveCheckUrl("not a url", null, "next.json"))
    }
}
