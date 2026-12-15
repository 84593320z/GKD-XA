package li.gkd.app.ui

import li.gkd.app.MainViewModel
import android.os.SystemClock
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.core.net.toUri
import top.yukonga.miuix.kmp.nav.core.NavKey
import com.kevinnzou.web.AccompanistWebViewClient
import com.kevinnzou.web.LoadingState
import com.kevinnzou.web.WebView
import com.kevinnzou.web.rememberWebViewState

import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import li.gkd.app.text.UiStrings
import li.gkd.app.MainActivity
import li.gkd.app.ui.component.PerfDropdownMenu
import li.gkd.app.ui.component.PerfDropdownMenuItem
import li.gkd.app.ui.style.scaffoldPadding
import li.gkd.app.util.AndroidTarget
import li.gkd.app.util.client
import li.gkd.app.util.json
import li.gkd.app.util.readBoundedBytes
import li.gkd.app.util.ToastUtils.copyText
import li.gkd.app.ui.share.launchUiAction
import li.gkd.app.util.IntentUtils

import java.io.IOException
import java.net.URI
import java.nio.charset.Charset
import li.gkd.app.util.TimeUtils.throttle
import li.gkd.app.ui.component.GkIconButton
import li.gkd.app.ui.component.GkIcons
import li.gkd.app.ui.component.GkPageScaffold
import li.gkd.app.ui.component.GkTopAppBar

@Serializable
data class WebViewRoute(val initUrl: String) : NavKey

@Composable
fun WebViewPage(route: WebViewRoute) {
    val initUrl = route.initUrl
    val mainVm = MainViewModel.requireCurrent()
    val webViewState = rememberWebViewState(url = initUrl)
    val webViewClient = remember { GkdWebViewClient() }
    DisposableEffect(webViewClient) {
        onDispose { webViewClient.close() }
    }
    var webView by remember { mutableStateOf<WebView?>(null) }
    GkPageScaffold(enableContentBlur = false, topBar = {
        GkTopAppBar(
            color = barColor,
            modifier = Modifier.fillMaxWidth(),
            navigationIcon = {
                GkIconButton(
                    imageVector = GkIcons.ArrowBack,
                    onClick = { mainVm.popPage() },
                )
            },
            titleText = if (webViewState.loadingState is LoadingState.Loading) {
                UiStrings.loading_progress
            } else {
                // webViewState.pageTitle 在调用 reload 后会变成 null
                webViewState.pageTitle ?: webView?.title ?: ""
            },
            actions = {
                if (chromeVersion in 1..<MINI_CHROME_VERSION) {
                    GkIconButton(
                        imageVector = GkIcons.WarningAmber,
                        onClick = throttle(mainVm.scope.launchUiAction {
                            mainVm.dialogRequests.showMessage(
                                title = UiStrings.compatibility_notice,
                                text = UiStrings.webview_outdated_notice(chromeVersion),
                            )
                        }),
                    )
                }
                var expanded by remember { mutableStateOf(false) }
                PerfDropdownMenu(
                    expanded = expanded,
                    onDismissRequest = { expanded = false },
                    enableWindowDim = false,
                    anchor = {
                        GkIconButton(imageVector = GkIcons.MoreVert, onClick = { expanded = true })
                    },
                ) {
                    if (webViewState.loadingState !is LoadingState.Loading) {
                        PerfDropdownMenuItem(
                            text = UiStrings.webview_reload,
                            onClick = {
                                expanded = false
                                webView?.let(webViewClient::reload)
                            }
                        )
                    }
                    PerfDropdownMenuItem(
                        text = UiStrings.link_copy,
                        onClick = {
                            expanded = false
                            copyText(webView?.url ?: initUrl)
                        }
                    )
                    PerfDropdownMenuItem(
                        text = UiStrings.link_open_external,
                        onClick = {
                            expanded = false
                            IntentUtils.openUri(webView?.url ?: initUrl)
                        }
                    )
                }
            }
        )
    }) { contentPadding ->
        WebView(
            modifier = Modifier
                .fillMaxSize()
                .scaffoldPadding(contentPadding),
            state = webViewState,
            client = webViewClient,
            onCreated = {
                webView = it
                it.settings.apply {
                    javaScriptEnabled = false
                    domStorageEnabled = false
                    if (AndroidTarget.TIRAMISU) {
                        setAlgorithmicDarkeningAllowed(false)
                    }
                }
            }
        )
    }
}

private const val MINI_CHROME_VERSION = 107
private val chromeVersion by lazy {
    WebView.getCurrentWebViewPackage()?.versionName?.run {
        splitToSequence('.').first().toIntOrNull()
    } ?: 0
}

internal const val DOC_CACHE_TTL_MS = 5 * 60 * 1000L
internal const val DOC_REFRESH_RETRY_MS = 30_000L
internal const val DOC_STALE_IF_ERROR_TTL_MS = 24 * 60 * 60 * 1000L
internal const val DOC_CACHE_MAX_AGE_MS = DOC_CACHE_TTL_MS + DOC_STALE_IF_ERROR_TTL_MS
internal const val DOC_CONNECT_TIMEOUT_MS = 5_000L
internal const val DOC_SOCKET_TIMEOUT_MS = 10_000L
internal const val DOC_REQUEST_TIMEOUT_MS = 15_000L
internal const val DOC_CONFIG_MAX_BYTES = 512 * 1024
internal const val DOC_MARKDOWN_MAX_BYTES = 2 * 1024 * 1024
internal const val DOC_HTML_CACHE_MAX_BYTES = 8 * 1024 * 1024
internal const val DOC_HTML_CACHE_MAX_ENTRIES = 16

internal fun isDocCacheUsable(cachedAt: Long, now: Long, allowStale: Boolean): Boolean {
    val maxAge = if (allowStale) DOC_CACHE_MAX_AGE_MS else DOC_CACHE_TTL_MS
    return now - cachedAt in 0 until maxAge
}

internal fun isDocCacheFresh(cachedAt: Long, now: Long): Boolean =
    isDocCacheUsable(cachedAt, now, allowStale = false)

internal fun <T> getUsableStaleDocCacheValue(cached: Pair<Long, T>?, now: Long): T? =
    cached?.takeIf { isDocCacheUsable(it.first, now, allowStale = true) }?.second

internal fun isDocHttpStatusSuccessful(statusCode: Int): Boolean = statusCode in 200..299

internal fun isDocContentLengthWithinLimit(contentLength: Long?, maxBytes: Int): Boolean =
    maxBytes > 0 && (contentLength == null || contentLength in 0..maxBytes.toLong())

internal fun isDocMarkdownSizeAllowed(byteCount: Int): Boolean =
    byteCount in 0..DOC_MARKDOWN_MAX_BYTES && byteCount <= DOC_HTML_CACHE_MAX_BYTES

internal fun isDocHtmlCacheWithinLimit(currentBytes: Int, incomingBytes: Int): Boolean =
    currentBytes >= 0 && incomingBytes in 0..DOC_HTML_CACHE_MAX_BYTES &&
        currentBytes.toLong() + incomingBytes.toLong() <= DOC_HTML_CACHE_MAX_BYTES.toLong()

internal suspend fun readDocResponseText(
    contentLengthHeader: String?,
    body: ByteReadChannel,
    maxBytes: Int,
    contentTypeHeader: String? = null,
): String {
    val contentLength = contentLengthHeader?.let {
        it.toLongOrNull() ?: throw DocMirrorFetchFailure("Invalid HTTP Content-Length")
    }
    if (!isDocContentLengthWithinLimit(contentLength, maxBytes)) {
        throw DocMirrorFetchFailure("HTTP response exceeds $maxBytes bytes")
    }
    val bytes = body.readBoundedBytes(maxBytes)
    return bytes.toString(docResponseCharset(contentTypeHeader))
}

/** Decode the bounded, already-decompressed body using the server's declared charset. */
private fun docResponseCharset(contentTypeHeader: String?): Charset = runCatching {
    val charset = contentTypeHeader?.let { header ->
        ContentType.parse(header).parameters
            .firstOrNull { it.name.equals("charset", ignoreCase = true) }
            ?.value
    }
    charset?.let(Charset::forName) ?: Charsets.UTF_8
}.getOrDefault(Charsets.UTF_8)

internal const val DOC_PACKAGE_VERSION = "0.0.1794925436093"
internal const val DOC_CONFIG_URL =
    "https://registry.npmmirror.com/@gkd-kit/docs/${DOC_PACKAGE_VERSION}/files/_config.json"

private const val DOC_MIRROR_BASE_PATH = "/@gkd-kit/docs/${DOC_PACKAGE_VERSION}/files/.vitepress/dist"
internal const val DOC_MIRROR_BASE_URL = "https://registry.npmmirror.com$DOC_MIRROR_BASE_PATH"
private val docClient by lazy { client.config { followRedirects = false } }

private class DocMirrorFetchFailure(message: String = "Documentation fetch failed") : IOException(message)

// A plain get() saves the entire body before the declared and streamed byte limits can run.
internal suspend fun HttpClient.fetchDocText(url: String, maxBytes: Int): String =
    prepareGet(url) {
        timeout {
            connectTimeoutMillis = DOC_CONNECT_TIMEOUT_MS
            socketTimeoutMillis = DOC_SOCKET_TIMEOUT_MS
            requestTimeoutMillis = DOC_REQUEST_TIMEOUT_MS
        }
    }.execute { response ->
        if (!isDocHttpStatusSuccessful(response.status.value)) throw DocMirrorFetchFailure()
        readDocResponseText(
            response.headers[HttpHeaders.ContentLength],
            response.bodyAsChannel(),
            maxBytes,
            response.headers[HttpHeaders.ContentType],
        )
    }

private fun unavailableDocResponse() = WebResourceResponse(
    "text/plain",
    "UTF-8",
    503,
    "Service Unavailable",
    mapOf("Cache-Control" to "no-store"),
    "Documentation temporarily unavailable.".byteInputStream(),
)

private fun blockedDocNavigationResponse() = WebResourceResponse(
    "text/plain",
    "UTF-8",
    403,
    "Forbidden",
    mapOf("Cache-Control" to "no-store"),
    "Insecure documentation navigation rejected.".byteInputStream(),
)

internal fun isTrustedDocNavigation(scheme: String?, host: String?, port: Int = -1): Boolean =
    scheme?.equals("https", ignoreCase = true) == true &&
        host?.equals("gkd.li", ignoreCase = true) == true && (port == -1 || port == 443)

// WebView coalesces mirror loads by decoded path. Reload the current query/fragment on that path.
internal fun shouldReloadDocPage(currentUrl: String?, path: String): Boolean {
    val current = currentUrl?.let { runCatching { URI(it) }.getOrNull() } ?: return false
    return current.rawUserInfo == null && isTrustedDocNavigation(current.scheme, current.host, current.port) &&
        current.path.orEmpty().ifEmpty { "/" } == path
}

@Serializable
internal data class DocConfig(
    val mirrorBaseUrl: String,
    val htmlUrlMap: Map<String, String>
)

internal fun resolveDocPageUrl(config: DocConfig, path: String): String? {
    val relativePath = config.htmlUrlMap[path] ?: return null
    val base = runCatching { URI(config.mirrorBaseUrl) }.getOrNull() ?: return null
    if (!isExpectedDocMirrorBase(base)) return null
    val safePath = safeDocAssetPath(relativePath) ?: return null
    val resolved = runCatching {
        URI("$DOC_MIRROR_BASE_URL/").resolve(safePath).normalize()
    }.getOrNull() ?: return null
    if (!resolved.scheme.equals("https", ignoreCase = true) ||
        !resolved.host.equals("registry.npmmirror.com", ignoreCase = true) ||
        resolved.rawUserInfo != null ||
        (resolved.port != -1 && resolved.port != 443) ||
        resolved.rawQuery != null || resolved.rawFragment != null ||
        resolved.rawPath?.startsWith("$DOC_MIRROR_BASE_PATH/") != true ||
        !resolved.rawPath.orEmpty().endsWith(".md")
    ) return null
    return resolved.toASCIIString()
}

internal data class DocPageMapping(val isMapped: Boolean, val url: String?)

internal fun resolveDocPageMapping(config: DocConfig, path: String): DocPageMapping {
    if (!config.htmlUrlMap.containsKey(path)) return DocPageMapping(isMapped = false, url = null)
    return DocPageMapping(isMapped = true, url = resolveDocPageUrl(config, path))
}

private fun isExpectedDocMirrorBase(base: URI): Boolean =
    base.scheme.equals("https", ignoreCase = true) &&
        base.host.equals("registry.npmmirror.com", ignoreCase = true) &&
        base.rawUserInfo == null &&
        (base.port == -1 || base.port == 443) &&
        base.rawQuery == null &&
        base.rawFragment == null &&
        base.rawPath == DOC_MIRROR_BASE_PATH

private fun safeDocAssetPath(path: String): String? {
    val mapped = runCatching { URI(path) }.getOrNull() ?: return null
    if (mapped.isAbsolute || mapped.isOpaque || mapped.rawAuthority != null ||
        mapped.rawUserInfo != null || mapped.rawQuery != null || mapped.rawFragment != null
    ) return null
    val rawPath = mapped.rawPath ?: return null
    if (rawPath.startsWith("//")) return null
    val relativeRawPath = rawPath.removePrefix("/")
    if (relativeRawPath.isEmpty() || relativeRawPath.startsWith("/")) return null
    val decodedPath = runCatching { URI(relativeRawPath).path }.getOrNull() ?: return null
    if (decodedPath.isEmpty() || decodedPath.startsWith("/") || '\\' in decodedPath) return null
    if (decodedPath.any { it.code < 0x20 || it.code == 0x7f }) return null
    if (decodedPath.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
    if (!decodedPath.endsWith(".md") || Regex("%[0-9a-fA-F]{2}").containsMatchIn(decodedPath)) return null
    return relativeRawPath
}

internal sealed interface DocPage {
    val needsRefresh: Boolean
    data class Unmapped(override val needsRefresh: Boolean = false) : DocPage
    data class Rejected(override val needsRefresh: Boolean = false) : DocPage
    data class Mirror(val html: String?, override val needsRefresh: Boolean) : DocPage
}

internal class DocMirrorCache(
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val fetchText: suspend (String, Int) -> String = { url, limit -> docClient.fetchDocText(url, limit) },
) {
    internal class RefreshTicket internal constructor(
        val path: String,
        val manual: Boolean,
        val generation: Long,
        var displayed: DocPage,
    )

    internal data class PageLoad(
        val page: DocPage,
        val refresh: RefreshTicket?,
        val supersedesPrevious: Boolean,
    )

    private data class CachedConfig(
        val cachedAt: Long,
        val value: DocConfig,
    ) {
        fun isFresh(time: Long) = isDocCacheFresh(cachedAt, time)
        fun isUsable(time: Long) = isDocCacheUsable(cachedAt, time, allowStale = true)
    }

    // One cache per WebView, used only for its main frame. Register navigation before dispatching IO:
    // a late worker for A must never replace B's config, body or retry state, including A -> B -> A.
    private var generation = 0L
    private var pending: RefreshTicket? = null
    private var manualRetryPath: String? = null
    private val failedAt = LinkedHashMap<String, Long>()
    private var cachedDocConfig: CachedConfig? = null
    private val cachedHtml = LinkedHashMap<String, Pair<Long, String>>()
    // Only references to entries still in cachedHtml. A remap must not renew their stale deadline.
    private val lastHtmlByPath = LinkedHashMap<String, Pair<Long, String>>()
    private var cachedHtmlBytes = 0

    @Synchronized
    fun page(path: String): DocPage {
        val time = now()
        val config = cachedDocConfig?.takeIf { it.isUsable(time) } ?: return DocPage.Mirror(null, true)
        val needsConfig = !config.isFresh(time) || path == manualRetryPath
        val mapping = resolveDocPageMapping(config.value, path)
        if (!mapping.isMapped) return DocPage.Unmapped(needsConfig)
        val url = mapping.url ?: return DocPage.Rejected(needsConfig)
        val cached = cachedHtml[url]
        if (cached != null && isDocCacheUsable(cached.first, time, allowStale = true)) {
            rememberHtml(path, cached)
        }
        return DocPage.Mirror(
            html = getUsableStaleDocCacheValue(lastHtmlByPath[path], time),
            needsRefresh = needsConfig || cached == null || !isDocCacheFresh(cached.first, time),
        )
    }

    @Synchronized
    fun allowManualRetry(path: String) {
        failedAt.remove(path)
        generation++
        pending = null
        manualRetryPath = path
    }

    @Synchronized
    fun prepare(path: String): PageLoad {
        val displayed = page(path)
        pending?.takeIf { it.path == path }?.let {
            // Queries and fragments share the mirror path. Compare with what this navigation saw,
            // even if an older HTML entry expired while the original request was in progress.
            it.displayed = displayed
            return PageLoad(displayed, null, supersedesPrevious = false)
        }
        generation++
        pending = null
        if (!displayed.needsRefresh) return PageLoad(displayed, null, supersedesPrevious = true)
        val failure = failedAt[path]
        if (failure != null && now() - failure in 0 until DOC_REFRESH_RETRY_MS) {
            return PageLoad(displayed, null, supersedesPrevious = true)
        }
        failedAt.remove(path)
        val ticket = RefreshTicket(path, path == manualRetryPath, generation, displayed)
        pending = ticket
        return PageLoad(displayed, ticket, supersedesPrevious = true)
    }

    // A successful worker can still be superseded before its posted UI callback runs.
    @Synchronized
    fun isLatest(ticket: RefreshTicket): Boolean = ticket.generation == generation

    @Synchronized
    private fun finish(ticket: RefreshTicket, failed: Boolean): Boolean {
        if (pending !== ticket) return false
        pending = null
        if (failed) {
            failedAt[ticket.path] = now()
            if (failedAt.size > DOC_HTML_CACHE_MAX_ENTRIES) failedAt.remove(failedAt.keys.first())
        }
        val previous = ticket.displayed
        return when (val current = page(ticket.path)) {
            is DocPage.Unmapped -> previous !is DocPage.Unmapped
            is DocPage.Rejected -> previous is DocPage.Unmapped || previous is DocPage.Mirror && previous.html != null
            is DocPage.Mirror -> current.html != null &&
                (previous is DocPage.Unmapped || current.html != (previous as? DocPage.Mirror)?.html)
        }
    }

    suspend fun refresh(path: String): Boolean = prepare(path).refresh?.let { refresh(it) } ?: false

    /** Only a newly available page or a changed document warrants a WebView reload. */
    suspend fun refresh(ticket: RefreshTicket): Boolean {
        var failed = false
        val reload: Boolean
        try {
            val config = getDocConfig(ticket)
            if (config != null) {
                synchronized(this) {
                    failed = !config.isFresh(now()) || ticket.path == manualRetryPath
                }
                resolveDocPageUrl(config.value, ticket.path)?.let { getFreshHtml(ticket, it) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        } catch (_: Exception) {
            failed = true
        } finally {
            reload = finish(ticket, failed)
        }
        return reload
    }

    private fun rememberHtml(path: String, cached: Pair<Long, String>) {
        lastHtmlByPath.remove(path)
        lastHtmlByPath[path] = cached
        if (lastHtmlByPath.size > DOC_HTML_CACHE_MAX_ENTRIES) lastHtmlByPath.remove(lastHtmlByPath.keys.first())
    }

    private fun removeHtml(url: String) {
        val removed = cachedHtml.remove(url) ?: return
        cachedHtmlBytes -= removed.second.toByteArray(Charsets.UTF_8).size
        lastHtmlByPath.values.removeAll { it === removed }
    }

    private fun cacheHtml(path: String, url: String, content: String, contentBytes: Int) {
        if (!isDocMarkdownSizeAllowed(contentBytes)) throw DocMirrorFetchFailure()
        val time = now()
        val expiredKeys = cachedHtml.entries
            .filter { !isDocCacheUsable(it.value.first, time, allowStale = true) }
            .map { it.key }
        expiredKeys.forEach(::removeHtml)
        removeHtml(url)
        while (cachedHtml.isNotEmpty() &&
            (cachedHtml.size >= DOC_HTML_CACHE_MAX_ENTRIES ||
                !isDocHtmlCacheWithinLimit(cachedHtmlBytes, contentBytes))
        ) {
            removeHtml(cachedHtml.keys.first())
        }
        if (!isDocHtmlCacheWithinLimit(cachedHtmlBytes, contentBytes)) throw DocMirrorFetchFailure()
        val cached = time to content
        cachedHtml[url] = cached
        rememberHtml(path, cached)
        cachedHtmlBytes += contentBytes
    }

    private suspend fun getDocConfig(ticket: RefreshTicket): CachedConfig? {
        synchronized(this) {
            if (pending !== ticket) return null
            val cached = cachedDocConfig
            if (!ticket.manual && cached != null && cached.isFresh(now())) return cached
        }
        return try {
            val configText = fetchText(DOC_CONFIG_URL, DOC_CONFIG_MAX_BYTES)
            val loaded = json.decodeFromString<DocConfig>(configText)
            if (!isExpectedDocMirrorBase(URI(loaded.mirrorBaseUrl))) throw DocMirrorFetchFailure()
            synchronized(this) {
                if (pending !== ticket) return null
                // Revoked and rejected paths must never be served from an old mapping.
                lastHtmlByPath.keys.removeAll { resolveDocPageUrl(loaded, it) == null }
                if (ticket.manual) manualRetryPath = null
                CachedConfig(now(), loaded).also { cachedDocConfig = it }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: InterruptedException) {
            throw e
        } catch (_: Exception) {
            synchronized(this) {
                if (pending !== ticket) return null
                cachedDocConfig?.takeIf { it.isUsable(now()) } ?: throw DocMirrorFetchFailure()
            }
        }
    }

    private suspend fun getFreshHtml(ticket: RefreshTicket, url: String) {
        synchronized(this) {
            if (pending !== ticket) return
            if (!ticket.manual) {
                cachedHtml[url]?.takeIf { isDocCacheFresh(it.first, now()) }?.let {
                    rememberHtml(ticket.path, it)
                    return
                }
            }
        }
        val content = fetchText(url, DOC_MARKDOWN_MAX_BYTES)
        val contentBytes = content.toByteArray(Charsets.UTF_8).size
        synchronized(this) {
            if (pending !== ticket) return
            cacheHtml(ticket.path, url, content, contentBytes)
        }
    }
}

private class GkdWebViewClient : AccompanistWebViewClient() {
    private val fetchJob = SupervisorJob()
    private val fetchScope = CoroutineScope(fetchJob + Dispatchers.IO)
    private val cache = DocMirrorCache()
    private var activeRefresh: Job? = null

    fun close() {
        fetchJob.cancel()
    }

    fun reload(view: WebView) {
        cache.allowManualRetry(view.url?.toUri()?.path.orEmpty().ifEmpty { "/" })
        view.reload()
    }

    @Synchronized
    private fun loadDocPage(view: WebView, path: String): DocPage {
        val load = cache.prepare(path)
        if (load.supersedesPrevious) activeRefresh?.cancel()
        val ticket = load.refresh ?: return load.page
        activeRefresh = fetchScope.launch {
            if (cache.refresh(ticket)) {
                view.post {
                    if (fetchJob.isActive && cache.isLatest(ticket) && shouldReloadDocPage(view.url, path)) {
                        view.reload()
                    }
                }
            }
        }
        return load.page
    }

    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
        val uri = request?.url ?: return super.shouldOverrideUrlLoading(view, request)
        if (uri.host.equals("gkd.li", ignoreCase = true)) {
            // Never let an insecure navigation to the documentation origin fall through to WebView.
            return !isTrustedDocNavigation(uri.scheme, uri.host, uri.port)
        }
        if (uri.scheme == "gkd") {
            (view?.context as? MainActivity)?.mainVm?.handleGkdUri(uri)
        } else {
            IntentUtils.openUri(uri)
        }
        return true
    }

    override fun shouldInterceptRequest(
        view: WebView?,
        request: WebResourceRequest?
    ): WebResourceResponse? {
        val url = request?.url
        if (request?.isForMainFrame == true && url?.host.equals("gkd.li", ignoreCase = true) &&
            !isTrustedDocNavigation(url?.scheme, url?.host, url?.port ?: -1)
        ) {
            return blockedDocNavigationResponse()
        }
        val docRequest = request?.takeIf {
            it.isForMainFrame && isTrustedDocNavigation(it.url.scheme, it.url.host, it.url.port) && it.method == "GET"
        } ?: return super.shouldInterceptRequest(view, request)

        val path = docRequest.url.path.orEmpty().ifEmpty { "/" }
        val page = if (view != null) loadDocPage(view, path) else cache.page(path)
        return when (page) {
            // A known unmapped path remains an ordinary site page even when config refresh fails.
            is DocPage.Unmapped -> super.shouldInterceptRequest(view, request)
            is DocPage.Rejected -> unavailableDocResponse()
            is DocPage.Mirror -> {
                val html = page.html ?: return unavailableDocResponse()
                WebResourceResponse("text/html", "UTF-8", html.byteInputStream())
            }
        }
    }
}
