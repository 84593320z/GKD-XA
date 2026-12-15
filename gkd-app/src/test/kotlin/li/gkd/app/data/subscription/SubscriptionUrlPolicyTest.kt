package li.gkd.app.data.subscription

import li.gkd.app.text.UiStrings
import li.gkd.db.SubsItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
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

    @Test fun explicitlyConfiguredPrivateLanSubscriptionMayContinueUsingHttp() {
        assertEquals(
            "http://192.168.1.20/v2.json",
            SubscriptionUrlPolicy.resolveUpdateUrl("http://192.168.1.20/subs.json", "v2.json"),
        )
        assertEquals(
            "http://192.168.1.20/version.json",
            SubscriptionUrlPolicy.resolveCheckUrl("http://192.168.1.20/subs.json", null, "version.json"),
        )
        assertNotNull(SubscriptionUrlPolicy.resolveUpdateUrl("http://192.168.1.20/subs.json", null))

        val localLanUrls = listOf(
            "http://nas.local/subs.json",
            "http://nas.lan/subs.json",
            "http://dns.home.arpa/subs.json",
            "http://rules/subs.json",
        )
        localLanUrls.forEach { configuredUrl ->
            assertFalse(SubscriptionUrlPolicy.isPublicHttpUrl(configuredUrl))
            assertEquals(configuredUrl, SubscriptionUrlPolicy.resolveUpdateUrl(configuredUrl, null))
            assertEquals(
                configuredUrl.removeSuffix("subs.json") + "next.json",
                SubscriptionUrlPolicy.resolveUpdateUrl(configuredUrl, "next.json"),
            )
            assertEquals(
                configuredUrl.removeSuffix("subs.json") + "check.json",
                SubscriptionUrlPolicy.resolveCheckUrl(configuredUrl, null, "check.json"),
            )
        }
        assertEquals(
            "http://router.lan/next.json",
            SubscriptionUrlPolicy.resolveUpdateUrl(
                "http://nas.local/subs.json",
                "http://router.lan/next.json",
            ),
        )
    }

    @Test fun rejectsUnsupportedSchemesCredentialsAndMalformedBase() {
        assertNull(SubscriptionUrlPolicy.resolveUpdateUrl("https://rules.example/subs.json", "file:///etc/passwd"))
        assertNull(SubscriptionUrlPolicy.resolveUpdateUrl("https://rules.example/subs.json", "http://user:pass@rules.example/subs.json"))
        assertNull(SubscriptionUrlPolicy.resolveCheckUrl("not a url", null, "next.json"))
    }

    @Test fun publicHttpSubscriptionIsFetchedOverHttpsAndMetadataCannotReintroduceCleartext() {
        assertTrue(SubscriptionUrlPolicy.isPublicHttpUrl("http://rules.example/subs.json"))
        assertFalse(SubscriptionUrlPolicy.isPublicHttpUrl("HTTPS://rules.example/subs.json"))
        assertFalse(SubscriptionUrlPolicy.isPublicHttpUrl("http://192.168.1.2/subs.json"))
        assertFalse(SubscriptionUrlPolicy.isPublicHttpUrl("http://localhost/subs.json"))
        assertFalse(SubscriptionUrlPolicy.isPublicHttpUrl("http://10.1.2.3/subs.json"))
        assertFalse(SubscriptionUrlPolicy.isPublicHttpUrl("http://nas.local/subs.json"))
        assertFalse(SubscriptionUrlPolicy.isPublicHttpUrl("http://nas.lan/subs.json"))
        assertFalse(SubscriptionUrlPolicy.isPublicHttpUrl("http://dns.home.arpa/subs.json"))
        assertFalse(SubscriptionUrlPolicy.isPublicHttpUrl("http://rules/subs.json"))
        assertEquals(
            "https://rules.example/subs.json?ref=main",
            SubscriptionUrlPolicy.resolveUpdateUrl("http://rules.example:80/subs.json?ref=main", null),
        )
        assertEquals("https://rules.example/v2.json", SubscriptionUrlPolicy.resolveRefreshUrl("http://rules.example/subs.json", "v2.json"))
        assertEquals(
            "https://rules.example/subs.json",
            SubscriptionUrlPolicy.resolveRefreshUrl("http://rules.example/subs.json", "http://cdn.example/subs.json"),
        )
        assertEquals(
            "https://rules.example/version.json",
            SubscriptionUrlPolicy.resolveCheckUrl("http://rules.example/subs.json", null, "version.json"),
        )
        assertNull(SubscriptionUrlPolicy.resolveCheckUrl("http://rules.example/subs.json", null, "http://192.168.1.2/version.json"))
        assertNull(SubscriptionUrlPolicy.resolveUpdateUrl("http://nas.local/subs.json", "http://cdn.example/subs.json"))
    }

    @Test fun numericIpv4ShorthandSubscriptionUrlsArePublicAndUpgraded() {
        mapOf(
            "http://134744072/subs.json" to "https://134744072/subs.json",
            "http://0x08080808/subs.json" to "https://0x08080808/subs.json",
        ).forEach { (plainUrl, secureUrl) ->
            assertTrue(SubscriptionUrlPolicy.isPublicHttpUrl(plainUrl))
            assertEquals(secureUrl, SubscriptionUrlPolicy.resolveUpdateUrl(plainUrl, null))
        }
    }

    @Test fun onlyPersistedLegacyPublicHttpSubscriptionsNeedTheDurableHttpsNotice() {
        val legacyPublic = SubsItem(id = 7, order = 0, updateUrl = "http://rules.example/subs.json")

        assertTrue(SubscriptionUrlPolicy.needsHttpsUpgradeNotice(legacyPublic))
        assertFalse(SubscriptionUrlPolicy.needsHttpsUpgradeNotice(legacyPublic.copy(updateUrl = "https://rules.example/subs.json")))
        assertFalse(SubscriptionUrlPolicy.needsHttpsUpgradeNotice(legacyPublic.copy(updateUrl = "http://192.168.1.20/subs.json")))
        assertFalse(SubscriptionUrlPolicy.needsHttpsUpgradeNotice(legacyPublic.copy(updateUrl = "http://nas.local/subs.json")))
        assertFalse(SubscriptionUrlPolicy.needsHttpsUpgradeNotice(legacyPublic.copy(updateUrl = null)))
    }

    @Test fun failedHttpsUpgradeKeepsFixedHintWithoutRawExceptionText() {
        val detail = "raw detail http://rules.example/subs.json"
        val upgraded = SubscriptionUrlPolicy.refreshFailure("http://rules.example/subs.json", java.net.ConnectException(detail))
        val message = safeSubscriptionErrorMessage(Exception("wrapper", upgraded))
        assertEquals(UiStrings.subscription_https_upgrade_failed(UiStrings.subscription_network_unavailable), message)
        assertFalse(message.contains("raw detail"))
        val plain = SubscriptionUrlPolicy.refreshFailure("https://rules.example/subs.json", java.net.ConnectException(detail))
        assertEquals(UiStrings.subscription_network_unavailable, safeSubscriptionErrorMessage(plain))
        assertEquals(UiStrings.subscription_update_url_request_failed, plain.message)
    }
}
