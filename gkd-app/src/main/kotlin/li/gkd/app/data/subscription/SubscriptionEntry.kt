package li.gkd.app.data.subscription

import li.gkd.app.data.RawSubscription
import li.gkd.app.text.UiStrings
import li.gkd.app.util.AiApiUrls
import li.gkd.app.util.NetworkUtils
import li.gkd.db.SubsItem
import java.net.URI

/** URL policy for metadata-controlled subscription refresh endpoints. */
internal object SubscriptionUrlPolicy {
    fun resolveUpdateUrl(configuredUrl: String, metadataUrl: String?): String? {
        val configured = normalizeConfigured(configuredUrl) ?: return null
        val candidate = if (metadataUrl == null) {
            configured
        } else {
            runCatching { URI(configured).resolve(metadataUrl).toString() }.getOrNull() ?: return null
        }
        return validate(candidate, metadata = metadataUrl != null, trustedBase = configured)
    }

    /** Invalid metadata must not block refresh via the original configured endpoint. */
    fun resolveRefreshUrl(configuredUrl: String, updateUrl: String?): String? =
        resolveUpdateUrl(configuredUrl, updateUrl) ?: resolveUpdateUrl(configuredUrl, null)

    fun resolveCheckUrl(configuredUrl: String, updateUrl: String?, checkUrl: String?): String? {
        val checkMetadataUrl = checkUrl ?: return null
        val configured = normalizeConfigured(configuredUrl) ?: return null
        val trustedUpdateUrl = resolveUpdateUrl(configuredUrl, updateUrl) ?: return null
        val candidate = runCatching { URI(trustedUpdateUrl).resolve(checkMetadataUrl).toString() }.getOrNull()
            ?: return null
        return validate(candidate, metadata = true, trustedBase = configured)
    }



    /** Derive the persistent list warning from the saved legacy URL. */
    fun needsHttpsUpgradeNotice(savedSubscription: SubsItem): Boolean =
        savedSubscription.updateUrl?.let(::isPublicHttpUrl) == true
    /** Reuse the app's plaintext policy: local and LAN hosts are exempt. */
    fun isPublicHttpUrl(url: String): Boolean =
        runCatching { URI(url).scheme }.getOrNull().equals("http", ignoreCase = true) &&
            !NetworkUtils.isLocalNetworkUrl(url) &&
            AiApiUrls.isPublicHttpUrl(url)

    /** A refresh that was upgraded from public HTTP keeps a fixed HTTPS hint when it fails. */
    fun refreshFailure(configuredUrl: String, cause: Throwable): Exception =
        if (isPublicHttpUrl(configuredUrl)) {
            SubscriptionHttpsUpgradeException(cause)
        } else {
            Exception(UiStrings.subscription_update_url_request_failed, cause)
        }

    /** Public HTTP links saved before the HTTPS rule are fetched over HTTPS instead of cleartext. */
    private fun normalizeConfigured(url: String): String? {
        val normalized = normalize(url) ?: return null
        if (!isPublicHttpUrl(normalized)) return normalized
        val uri = URI(normalized)
        val authority = if (uri.port == 80) uri.rawAuthority.substringBeforeLast(':') else uri.rawAuthority
        return "https://$authority${uri.rawPath.orEmpty()}" +
            uri.rawQuery?.let { "?$it" }.orEmpty() +
            uri.rawFragment?.let { "#$it" }.orEmpty()
    }

    private fun normalize(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        if (!uri.isAbsolute || uri.host.isNullOrBlank() || uri.rawUserInfo != null) return null
        if (uri.scheme?.lowercase() !in setOf("https", "http")) return null
        return uri.normalize().toString()
    }

    private fun validate(url: String, metadata: Boolean, trustedBase: String): String? {
        val normalized = normalize(url) ?: return null
        val trustedScheme = runCatching { URI(trustedBase).scheme?.lowercase() }.getOrNull()
        val actualScheme = URI(normalized).scheme.lowercase()
        if (metadata && trustedScheme == "https" && actualScheme != "https") return null
        // Metadata must not move a subscription onto a public cleartext endpoint either.
        if (isPublicHttpUrl(normalized)) return null
        return normalized
    }
}

/** Preserve the upgrade marker until the failure is classified, without freezing a locale. */
internal class SubscriptionHttpsUpgradeException(cause: Throwable) : Exception(null, cause) {
    override val message: String get() = safeSubscriptionErrorMessage(this)
}

private fun resolveCheckUpdateUrl(
    subsItem: SubsItem,
    subscription: RawSubscription?,
): String? {
    val configuredUrl = subsItem.updateUrl ?: return null
    return SubscriptionUrlPolicy.resolveCheckUrl(
        configuredUrl = configuredUrl,
        updateUrl = subscription?.updateUrl,
        checkUrl = subscription?.checkUpdateUrl,
    )
}

sealed class SubscriptionEntry {
    abstract val subsItem: SubsItem
    abstract val subscription: RawSubscription?
    val checkUpdateUrl by lazy { resolveCheckUpdateUrl(subsItem, subscription) }
}

data class SubsEntry(
    override val subsItem: SubsItem,
    override val subscription: RawSubscription?,
) : SubscriptionEntry()

data class UsedSubsEntry(
    override val subsItem: SubsItem,
    override val subscription: RawSubscription,
) : SubscriptionEntry()
