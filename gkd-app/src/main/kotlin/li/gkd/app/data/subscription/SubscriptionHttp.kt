package li.gkd.app.data.subscription

import io.ktor.client.HttpClient
import io.ktor.client.plugins.api.*
import java.io.IOException
import li.gkd.app.util.downloadTextBounded

/**
 * HttpClient installs HttpRedirect before user-configured plugins, so this downstream Send
 * interceptor sees resolved redirect destinations before Ktor dispatches them to the engine.
 */
private val SubscriptionHttpRedirectGuard = createClientPlugin("SubscriptionHttpRedirectGuard") {
    on(Send) { request ->
        if (SubscriptionUrlPolicy.isPublicHttpUrl(request.url.buildString())) {
            throw IOException("Subscription response used public HTTP")
        }
        proceed(request)
    }
}

/** Download subscription text while preserving Ktor redirects and rejecting public cleartext hops. */
internal suspend fun HttpClient.downloadSubscriptionTextBounded(
    url: String,
    maxBytes: Int = 8 * 1024 * 1024,
    timeoutMillis: Long = 60_000,
): String = config {
    install(SubscriptionHttpRedirectGuard)
}.use { guardedClient ->
    guardedClient.downloadTextBounded(
        url = url,
        maxBytes = maxBytes,
        timeoutMillis = timeoutMillis,
        validateResponseUrl = { responseUrl ->
            if (SubscriptionUrlPolicy.isPublicHttpUrl(responseUrl)) {
                throw IOException("Subscription response used public HTTP")
            }
        },
    )
}
