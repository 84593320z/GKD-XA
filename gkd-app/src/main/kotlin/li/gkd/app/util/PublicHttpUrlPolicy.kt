package li.gkd.app.util

import java.io.IOException
import java.net.URI
import okhttp3.Interceptor

/** Upgrades public image URLs while retaining the app's local/LAN HTTP exception. */
internal object PublicHttpUrlPolicy {
    fun upgradePublicHttpToHttpsOrKeepPrivate(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (!uri.isAbsolute || uri.host.isNullOrBlank() || uri.rawUserInfo != null) return null

        return when (scheme) {
            "https" -> url
            "http" -> {
                val authority = uri.rawAuthority ?: return null
                val plainHttpUrl = "http://$authority"
                if (NetworkUtils.isLocalNetworkUrl(plainHttpUrl)) return url
                if (!AiApiUrls.isPublicHttpUrl(plainHttpUrl)) return url
                val httpsAuthority = if (uri.port == 80) authority.substringBeforeLast(':') else authority
                "https://$httpsAuthority${uri.rawPath.orEmpty()}" +
                    uri.rawQuery?.let { "?$it" }.orEmpty() +
                    uri.rawFragment?.let { "#$it" }.orEmpty()
            }
            else -> null
        }
    }

    /** Rejects public cleartext on every network exchange, including redirect follow-ups. */
    fun networkInterceptor(): Interceptor = Interceptor { chain ->
        val request = chain.request()
        val requestUrl = request.url.toString()
        if (upgradePublicHttpToHttpsOrKeepPrivate(requestUrl) != requestUrl) {
            throw IOException("Blocked unsafe public HTTP image request")
        }
        chain.proceed(request)
    }
}
