package li.gkd.app.data.subscription

import li.gkd.app.data.RawSubscription
import li.gkd.db.SubsItem
import java.net.URI

/** URL policy for metadata-controlled subscription refresh endpoints. */
internal object SubscriptionUrlPolicy {
    fun resolveUpdateUrl(configuredUrl: String, metadataUrl: String?): String? {
        val configured = normalize(configuredUrl) ?: return null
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
        val trustedUpdateUrl = resolveUpdateUrl(configuredUrl, updateUrl) ?: return null
        val candidate = runCatching { URI(trustedUpdateUrl).resolve(checkMetadataUrl).toString() }.getOrNull()
            ?: return null
        return validate(candidate, metadata = true, trustedBase = configuredUrl)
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
        return normalized
    }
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
