package li.gkd.app.ui

import io.ktor.utils.io.ByteReadChannel
import java.nio.charset.StandardCharsets
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class DocMirrorPolicyTest {
    private val configText = """{"mirrorBaseUrl":"$DOC_MIRROR_BASE_URL","htmlUrlMap":{"/guide":"guide.md","/other":"other.md","/invalid":"../bad.md"}}"""

    @Test
    fun stalePageSurvivesOfflineRefreshWithoutReloadOrImmediateRetry() = runTest {
        var now = 0L
        var offline = false
        var html = "first page"
        val requests = mutableListOf<String>()
        val cache = DocMirrorCache(now = { now }) { url, _ ->
            requests += url
            if (offline) throw IOException("offline")
            if (url == DOC_CONFIG_URL) configText else html
        }
        assertTrue(cache.refresh("/guide"))
        assertEquals(DocPage.Mirror(html, false), cache.page("/guide"))
        now = DOC_CACHE_TTL_MS
        offline = true
        assertFalse(cache.refresh("/guide"))
        assertEquals(DocPage.Mirror(html, true), cache.page("/guide"))
        val afterFailure = requests.size
        now += DOC_REFRESH_RETRY_MS - 1
        repeat(5) { assertFalse(cache.refresh("/guide")) }
        assertEquals(afterFailure, requests.size)

        offline = false
        html = "updated page"
        now++
        assertTrue(cache.refresh("/guide"))
        assertEquals(DocPage.Mirror(html, false), cache.page("/guide"))
        assertFalse(cache.refresh("/guide"))
        assertEquals(afterFailure + 2, requests.size)
    }

    @Test
    fun bodyFailureDoesNotRenewStaleTimestampAndManualRetryCanRecover() = runTest {
        var now = 0L
        var failBody = false
        var bodyRequests = 0
        val cache = DocMirrorCache(now = { now }) { url, _ ->
            if (url == DOC_CONFIG_URL) configText else {
                bodyRequests++
                if (failBody) throw IOException("offline")
                "page"
            }
        }
        assertTrue(cache.refresh("/guide"))
        now = DOC_CACHE_MAX_AGE_MS - 1
        failBody = true
        assertFalse(cache.refresh("/guide"))
        assertEquals(DocPage.Mirror("page", true), cache.page("/guide"))
        now++
        assertEquals(DocPage.Mirror(null, true), cache.page("/guide"))
        failBody = false
        assertFalse(cache.refresh("/guide"))
        assertEquals(2, bodyRequests)
        cache.allowManualRetry("/guide")
        assertTrue(cache.refresh("/guide"))
        assertEquals(DocPage.Mirror("page", false), cache.page("/guide"))
    }

    @Test
    fun unchangedBodyAndPartialConfigFailureDoNotTriggerReloadLoops() = runTest {
        var now = 0L
        var failConfig = false
        var configRequests = 0
        val cache = DocMirrorCache(now = { now }) { url, _ ->
            if (url == DOC_CONFIG_URL) {
                configRequests++
                if (failConfig) throw IOException("offline")
                configText
            } else "page"
        }
        assertTrue(cache.refresh("/guide"))
        now += DOC_CACHE_TTL_MS
        assertFalse(cache.refresh("/guide"))
        assertEquals(DocPage.Mirror("page", false), cache.page("/guide"))
        now += DOC_CACHE_TTL_MS
        failConfig = true
        assertFalse(cache.refresh("/guide"))
        assertFalse(cache.refresh("/guide"))
        assertEquals(3, configRequests)
        assertEquals(DocPage.Mirror("page", true), cache.page("/guide"))
        failConfig = false
        now += DOC_REFRESH_RETRY_MS
        assertFalse(cache.refresh("/guide"))
        assertEquals(4, configRequests)
        assertEquals(DocPage.Mirror("page", false), cache.page("/guide"))
    }

    @Test
    fun anotherPageRefreshPreservesUsableStaleHtmlAndRejectsInvalidMappings() = runTest {
        var now = 0L
        val cache = DocMirrorCache(now = { now }) { url, _ ->
            if (url == DOC_CONFIG_URL) configText else url.substringAfterLast('/')
        }
        assertTrue(cache.refresh("/unmapped"))
        assertEquals(DocPage.Unmapped(), cache.page("/unmapped"))
        assertFalse(cache.refresh("/invalid"))
        assertEquals(DocPage.Rejected(), cache.page("/invalid"))
        assertTrue(cache.refresh("/guide"))
        now += DOC_CACHE_TTL_MS
        assertTrue(cache.refresh("/other"))
        assertEquals(DocPage.Mirror("guide.md", true), cache.page("/guide"))
        assertEquals(DocPage.Mirror("other.md", false), cache.page("/other"))
    }

    @Test
    fun cachedRejectedMappingRecoversAfterConfigRefreshAndManualRetry() = runTest {
        var now = 0L
        var configText = """{"mirrorBaseUrl":"$DOC_MIRROR_BASE_URL","htmlUrlMap":{"/guide":"../invalid.md"}}"""
        var configRequests = 0
        val cache = DocMirrorCache(now = { now }) { url, _ ->
            if (url == DOC_CONFIG_URL) {
                configRequests++
                configText
            } else "repaired page"
        }

        assertFalse(cache.refresh("/guide"))
        assertEquals(DocPage.Rejected(), cache.page("/guide"))
        assertEquals(1, configRequests)

        // An explicit reload must bypass the still-fresh negative mapping.
        configText = """{"mirrorBaseUrl":"$DOC_MIRROR_BASE_URL","htmlUrlMap":{"/guide":"guide.md"}}"""
        cache.allowManualRetry("/guide")
        assertTrue(cache.refresh("/guide"))
        assertEquals(DocPage.Mirror("repaired page", false), cache.page("/guide"))
        assertEquals(2, configRequests)

        // Later config TTL refreshes must also be able to replace an invalid cached mapping.
        configText = """{"mirrorBaseUrl":"$DOC_MIRROR_BASE_URL","htmlUrlMap":{"/guide":"%2e%2e/invalid.md"}}"""
        now += DOC_CACHE_TTL_MS
        assertEquals(DocPage.Mirror("repaired page", needsRefresh = true), cache.page("/guide"))
        assertTrue(cache.refresh("/guide"))
        assertEquals(DocPage.Rejected(), cache.page("/guide"))
        configText = """{"mirrorBaseUrl":"$DOC_MIRROR_BASE_URL","htmlUrlMap":{"/guide":"next.md"}}"""
        now += DOC_CACHE_TTL_MS
        assertTrue(cache.refresh("/guide"))
        assertEquals(DocPage.Mirror("repaired page", false), cache.page("/guide"))
        assertEquals(4, configRequests)
    }

    @Test
    fun manualRetrySupersedesPendingFailureAndOldFailureCannotRestoreBackoff() = runTest {
        var now = 0L
        var configRequests = 0
        var html = "manual result"
        val oldRequestStarted = CompletableDeferred<Unit>()
        val releaseOldRequest = CompletableDeferred<Unit>()
        val cache = DocMirrorCache(now = { now }) { url, _ ->
            if (url == DOC_CONFIG_URL) {
                configRequests++
                if (configRequests == 1) {
                    oldRequestStarted.complete(Unit)
                    releaseOldRequest.await()
                    throw IOException("old request failed")
                }
                configText
            } else html
        }

        val oldRefresh = async { cache.refresh("/guide") }
        oldRequestStarted.await()

        cache.allowManualRetry("/guide")
        assertTrue(cache.refresh("/guide"))
        assertEquals(DocPage.Mirror("manual result", false), cache.page("/guide"))

        // Make the successful response stale so an incorrectly recorded old failure would block it.
        now += DOC_CACHE_TTL_MS
        releaseOldRequest.complete(Unit)
        oldRefresh.join()
        assertFalse(oldRefresh.await())
        assertEquals(DocPage.Mirror("manual result", true), cache.page("/guide"))

        html = "latest result"
        assertTrue(cache.refresh("/guide"))
        assertEquals(DocPage.Mirror("latest result", false), cache.page("/guide"))
        assertEquals(3, configRequests)
    }

    @Test
    fun manualRetryFetchesHtmlEvenWhenMirrorUrlCacheIsFresh() = runTest {
        var bodyRequests = 0
        var html = "cached result"
        val cache = DocMirrorCache(now = { 0L }) { url, _ ->
            if (url == DOC_CONFIG_URL) configText else {
                bodyRequests++
                html
            }
        }

        assertTrue(cache.refresh("/guide"))
        assertEquals(DocPage.Mirror("cached result", false), cache.page("/guide"))
        assertEquals(1, bodyRequests)

        html = "updated result"
        cache.allowManualRetry("/guide")
        assertTrue(cache.refresh("/guide"))
        assertEquals(2, bodyRequests)
        assertEquals(DocPage.Mirror("updated result", false), cache.page("/guide"))
    }

    @Test
    fun lateOldHtmlResultCannotOverwriteManualReloadCache() = runTest {
        var now = 0L
        var bodyRequests = 0
        val oldBodyStarted = CompletableDeferred<Unit>()
        val releaseOldBody = CompletableDeferred<Unit>()
        val cache = DocMirrorCache(now = { now }) { url, _ ->
            if (url == DOC_CONFIG_URL) configText else when (++bodyRequests) {
                1 -> "initial result"
                2 -> {
                    oldBodyStarted.complete(Unit)
                    releaseOldBody.await()
                    "late old result"
                }
                3 -> "manual result"
                else -> "latest result"
            }
        }

        assertTrue(cache.refresh("/guide"))
        now += DOC_CACHE_TTL_MS
        val oldRefresh = async { cache.refresh("/guide") }
        oldBodyStarted.await()

        cache.allowManualRetry("/guide")
        assertTrue(cache.refresh("/guide"))
        assertEquals(DocPage.Mirror("manual result", false), cache.page("/guide"))

        now += DOC_CACHE_TTL_MS
        releaseOldBody.complete(Unit)
        oldRefresh.join()
        assertFalse(oldRefresh.await())
        assertEquals(DocPage.Mirror("manual result", true), cache.page("/guide"))

        assertTrue(cache.refresh("/guide"))
        assertEquals(DocPage.Mirror("latest result", false), cache.page("/guide"))
    }

    @Test
    fun staleAndManualUnmappedConfigFailuresKeepOriginalFallbackAndCanRecover() = runTest {
        var now = 0L
        var offline = false
        var configRequests = 0
        var config = """{"mirrorBaseUrl":"$DOC_MIRROR_BASE_URL","htmlUrlMap":{}}"""
        val cache = DocMirrorCache(now = { now }) { url, _ ->
            if (url == DOC_CONFIG_URL) {
                configRequests++
                if (offline) throw IOException("offline")
                config
            } else "recovered page"
        }

        assertTrue(cache.refresh("/guide"))
        assertEquals(DocPage.Unmapped(), cache.page("/guide"))

        now += DOC_CACHE_TTL_MS
        offline = true
        assertEquals(DocPage.Unmapped(needsRefresh = true), cache.page("/guide"))
        assertFalse(cache.refresh("/guide"))
        assertEquals(DocPage.Unmapped(needsRefresh = true), cache.page("/guide"))

        cache.allowManualRetry("/guide")
        assertEquals(DocPage.Unmapped(needsRefresh = true), cache.page("/guide"))
        assertFalse(cache.refresh("/guide"))
        assertEquals(DocPage.Unmapped(needsRefresh = true), cache.page("/guide"))

        offline = false
        config = """{"mirrorBaseUrl":"$DOC_MIRROR_BASE_URL","htmlUrlMap":{"/guide":"guide.md"}}"""
        cache.allowManualRetry("/guide")
        assertTrue(cache.refresh("/guide"))
        assertEquals(DocPage.Mirror("recovered page", false), cache.page("/guide"))
        assertEquals(4, configRequests)
    }

    @Test
    fun concurrentRefreshIsCoalescedAndCancellationLeavesNoRetryPenalty() = runTest {
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var requests = 0
        val cache = DocMirrorCache(now = { 0L }) { url, _ ->
            requests++
            started.complete(Unit)
            resume.await()
            if (url == DOC_CONFIG_URL) configText else "page"
        }
        val first = async { cache.refresh("/guide") }
        started.await()
        assertFalse(cache.refresh("/guide"))
        assertEquals(1, requests)
        first.cancelAndJoin()
        assertTrue(first.isCancelled)
        resume.complete(Unit)
        assertTrue(cache.refresh("/guide"))
        assertEquals(3, requests)
    }

    @Test
    fun failedStatusAndCancellationNeverPopulateTheHtmlCache() = runTest {
        var now = 0L
        var bodyMode = "status"
        var bodyRequests = 0
        val cache = DocMirrorCache(now = { now }) { url, _ ->
            if (url == DOC_CONFIG_URL) configText else {
                bodyRequests++
                when (bodyMode) {
                    "status" -> throw IOException("HTTP 404")
                    "cancel" -> throw CancellationException("caller cancelled")
                    else -> "complete page"
                }
            }
        }

        assertFalse(cache.refresh("/guide"))
        assertEquals(DocPage.Mirror(null, true), cache.page("/guide"))

        now += DOC_REFRESH_RETRY_MS
        bodyMode = "cancel"
        val cancellation = runCatching { cache.refresh("/guide") }.exceptionOrNull()
        assertTrue("$cancellation", cancellation is CancellationException)
        assertEquals(DocPage.Mirror(null, true), cache.page("/guide"))

        bodyMode = "success"
        assertTrue(cache.refresh("/guide"))
        assertEquals(DocPage.Mirror("complete page", false), cache.page("/guide"))
        assertEquals(3, bodyRequests)
    }

    @Test
    fun newestMainFrameNavigationOwnsTheSharedConfigAndOldWorkerCannotOverwriteIt() = runTest {
        var now = 0L
        var configRequests = 0
        var pageRevision = 0
        val oldConfigStarted = CompletableDeferred<Unit>()
        val releaseOldConfig = CompletableDeferred<Unit>()
        val cache = DocMirrorCache(now = { now }) { url, _ ->
            if (url == DOC_CONFIG_URL) {
                when (++configRequests) {
                    1 -> configText
                    2 -> {
                        oldConfigStarted.complete(Unit)
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                            releaseOldConfig.await()
                        }
                        """{"mirrorBaseUrl":"$DOC_MIRROR_BASE_URL","htmlUrlMap":{}}"""
                    }
                    else -> configText
                }
            } else "revision-${pageRevision}:${url.substringAfterLast('/')}"
        }
        assertTrue(cache.refresh("/guide"))
        assertTrue(cache.refresh("/other"))
        now += DOC_CACHE_TTL_MS
        pageRevision = 1

        val oldGuide = cache.prepare("/guide").refresh!!
        val oldWorker = async { cache.refresh(oldGuide) }
        oldConfigStarted.await()

        val other = cache.prepare("/other")
        assertTrue(other.supersedesPrevious)
        val otherTicket = other.refresh!!
        val otherWorker = async { cache.refresh(otherTicket) }
        assertTrue(otherWorker.await())
        assertFalse(cache.isLatest(oldGuide))

        // Returning to A is a new navigation generation, not a continuation of the old A request.
        val returnedGuide = cache.prepare("/guide")
        assertTrue(returnedGuide.supersedesPrevious)
        val currentGuide = returnedGuide.refresh!!
        assertTrue(cache.refresh(currentGuide))
        releaseOldConfig.complete(Unit)
        assertFalse(oldWorker.await())
        assertEquals(DocPage.Mirror("revision-1:guide.md", false), cache.page("/guide"))
        assertEquals(DocPage.Mirror("revision-1:other.md", false), cache.page("/other"))
    }

    @Test
    fun samePathQueryNavigationCoalescesAndReloadChecksTheCurrentQuery() = runTest {
        val cache = DocMirrorCache(now = { 0L }) { url, _ ->
            if (url == DOC_CONFIG_URL) configText else "page"
        }
        val first = cache.prepare("/guide")
        assertTrue(first.supersedesPrevious)
        assertTrue(first.refresh != null)

        // The cache key is the main-frame path; WebView must reload whatever query is current.
        val samePath = cache.prepare("/guide")
        assertFalse(samePath.supersedesPrevious)
        assertNull(samePath.refresh)
        assertTrue(shouldReloadDocPage("https://gkd.li/guide?revision=2#section", "/guide"))
        assertFalse(shouldReloadDocPage("https://gkd.li/other?revision=2", "/guide"))
    }

    @Test
    fun cacheEntriesExpireAtFiveMinutesAndRejectFutureTimestamps() {
        assertEquals(true, isDocCacheFresh(1_000L, 1_000L))
        assertEquals(true, isDocCacheFresh(1_000L, 300_999L))
        assertEquals(false, isDocCacheFresh(1_000L, 301_000L))
        assertEquals(false, isDocCacheFresh(1_000L, 999L))
    }

    @Test
    fun pinsConfigFetchAndResolvesPackageRelativeMarkdown() {
        assertEquals("0.0.1794925436093", DOC_PACKAGE_VERSION)
        assertEquals(
            "https://registry.npmmirror.com/@gkd-kit/docs/0.0.1794925436093/files/_config.json",
            DOC_CONFIG_URL,
        )
        assertEquals(
            "https://registry.npmmirror.com/@gkd-kit/docs/0.0.1794925436093/files/.vitepress/dist",
            DOC_MIRROR_BASE_URL,
        )

        val config = DocConfig(
            mirrorBaseUrl = DOC_MIRROR_BASE_URL,
            htmlUrlMap = mapOf(
                "/guide" to "/guide/index_.md",
                "/home" to "/index_.md",
                "/relative" to "guide/relative_.md",
            ),
        )
        assertEquals(
            "https://registry.npmmirror.com/@gkd-kit/docs/0.0.1794925436093/files/.vitepress/dist/guide/index_.md",
            resolveDocPageUrl(config, "/guide"),
        )
        assertEquals(
            "https://registry.npmmirror.com/@gkd-kit/docs/0.0.1794925436093/files/.vitepress/dist/index_.md",
            resolveDocPageUrl(config, "/home"),
        )
        assertEquals(
            "https://registry.npmmirror.com/@gkd-kit/docs/0.0.1794925436093/files/.vitepress/dist/guide/relative_.md",
            resolveDocPageUrl(config, "/relative"),
        )
    }

    @Test
    fun rejectsUnpinnedBaseOriginsAndPackagePaths() {
        val config = DocConfig(
            mirrorBaseUrl = DOC_MIRROR_BASE_URL,
            htmlUrlMap = mapOf("/guide" to "/guide/index_.md"),
        )
        val invalidBases = listOf(
            "http://registry.npmmirror.com/@gkd-kit/docs/0.0.1794925436093/files/.vitepress/dist",
            "https://registry.npmmirror.com/@gkd-kit/docs/0.0.1794925436092/files/.vitepress/dist",
            "https://registry.npmmirror.com/@gkd-kit/docs/latest/files/.vitepress/dist",
            "https://registry.npmmirror.com.attacker.example/@gkd-kit/docs/0.0.1794925436093/files/.vitepress/dist",
            "file://registry.npmmirror.com/@gkd-kit/docs/0.0.1794925436093/files/.vitepress/dist",
            "https://registry.npmmirror.com/@gkd-kit/docs/0.0.1794925436093/files/",
            "https://registry.npmmirror.com:444/@gkd-kit/docs/0.0.1794925436093/files/.vitepress/dist",
            "https://attacker.example/@gkd-kit/docs/0.0.1794925436093/files/.vitepress/dist",
            "https://user:secret@registry.npmmirror.com/@gkd-kit/docs/0.0.1794925436093/files/.vitepress/dist",
        )
        invalidBases.forEach { base ->
            assertNull(resolveDocPageUrl(config.copy(mirrorBaseUrl = base), "/guide"))
        }
        assertNull(resolveDocPageUrl(config.copy(htmlUrlMap = emptyMap()), "/guide"))
    }

    @Test
    fun staleCacheFallbackIsBoundedAndRejectsFutureEntries() {
        val cached = 1_000L to "cached page"
        assertEquals("cached page", getUsableStaleDocCacheValue(cached, 1_000L + DOC_CACHE_TTL_MS))
        assertEquals(
            "cached page",
            getUsableStaleDocCacheValue(cached, 1_000L + DOC_CACHE_MAX_AGE_MS - 1),
        )
        assertNull(getUsableStaleDocCacheValue(cached, 1_000L + DOC_CACHE_MAX_AGE_MS))
        assertNull(getUsableStaleDocCacheValue(cached, 999L))
    }

    @Test
    fun documentationNavigationRequiresHttpsOnTheExactHost() {
        assertEquals(true, isTrustedDocNavigation("https", "gkd.li"))
        assertEquals(true, isTrustedDocNavigation("HTTPS", "GKD.LI"))
        assertEquals(true, isTrustedDocNavigation("https", "gkd.li", 443))
        assertEquals(false, isTrustedDocNavigation("https", "gkd.li", 8443))
        assertEquals(false, isTrustedDocNavigation("http", "gkd.li"))
        assertEquals(false, isTrustedDocNavigation("file", "gkd.li"))
        assertEquals(false, isTrustedDocNavigation("https", "gkd.li.attacker.example"))
    }

    @Test
    fun documentationBodiesAreBoundedForDeclaredAndChunkedResponses() = runBlocking {
        val maxBytes = 3
        assertTrue(isDocContentLengthWithinLimit(null, maxBytes))
        assertTrue(isDocContentLengthWithinLimit(maxBytes.toLong(), maxBytes))
        assertFalse(isDocContentLengthWithinLimit(maxBytes + 1L, maxBytes))
        assertFalse(isDocContentLengthWithinLimit(-1L, maxBytes))
        assertEquals("abc", readDocResponseText(null, ByteReadChannel("abc".toByteArray()), maxBytes))
        assertEquals("abc", readDocResponseText("3", ByteReadChannel("abc".toByteArray()), maxBytes))

        val declaredFailure = runCatching {
            readDocResponseText("4", ByteReadChannel("abc".toByteArray()), maxBytes)
        }.exceptionOrNull()
        assertEquals("HTTP response exceeds 3 bytes", declaredFailure?.message)

        val invalidLengthFailure = runCatching {
            readDocResponseText("not-a-length", ByteReadChannel("abc".toByteArray()), maxBytes)
        }.exceptionOrNull()
        assertEquals("Invalid HTTP Content-Length", invalidLengthFailure?.message)

        var streamedOversizeRejected = false
        try {
            readDocResponseText(null, ByteReadChannel("abcd".toByteArray()), maxBytes)
        } catch (_: Exception) {
            streamedOversizeRejected = true
        }
        assertTrue(streamedOversizeRejected)
    }

    @Test
    fun documentationBodyUsesDeclaredCharsetAfterStreamingBoundCheck() = runBlocking {
        val body = "café".toByteArray(StandardCharsets.ISO_8859_1)
        assertEquals(
            "café",
            readDocResponseText(
                contentLengthHeader = body.size.toString(),
                body = ByteReadChannel(body),
                maxBytes = body.size,
                contentTypeHeader = "text/markdown; charset=ISO-8859-1",
            ),
        )
    }

    @Test
    fun documentationHtmlCacheHasAnAggregateByteLimit() {
        assertTrue(isDocMarkdownSizeAllowed(DOC_MARKDOWN_MAX_BYTES))
        assertFalse(isDocMarkdownSizeAllowed(DOC_MARKDOWN_MAX_BYTES + 1))
        assertTrue(isDocHtmlCacheWithinLimit(DOC_HTML_CACHE_MAX_BYTES - DOC_MARKDOWN_MAX_BYTES, DOC_MARKDOWN_MAX_BYTES))
        assertFalse(isDocHtmlCacheWithinLimit(DOC_HTML_CACHE_MAX_BYTES - 1, 2))
        assertFalse(isDocHtmlCacheWithinLimit(0, DOC_HTML_CACHE_MAX_BYTES + 1))
        assertEquals(16, DOC_HTML_CACHE_MAX_ENTRIES)
    }

    @Test
    fun acceptsOnlySuccessfulHttpStatusesForDocumentation() {
        assertEquals(true, isDocHttpStatusSuccessful(200))
        assertEquals(true, isDocHttpStatusSuccessful(299))
        assertEquals(false, isDocHttpStatusSuccessful(300))
        assertEquals(false, isDocHttpStatusSuccessful(404))
    }

    @Test
    fun documentationFetchTimeoutsAreBounded() {
        assertEquals(5_000L, DOC_CONNECT_TIMEOUT_MS)
        assertEquals(10_000L, DOC_SOCKET_TIMEOUT_MS)
        assertEquals(15_000L, DOC_REQUEST_TIMEOUT_MS)
    }

    @Test
    fun distinguishesUnmappedPagesFromRejectedMappedUrls() {
        val config = DocConfig(
            mirrorBaseUrl = DOC_MIRROR_BASE_URL,
            htmlUrlMap = mapOf(
                "/safe" to "/guide/index_.md",
                "/invalid" to "//attacker.example/payload.md",
            ),
        )
        assertEquals(DocPageMapping(isMapped = false, url = null), resolveDocPageMapping(config, "/other"))
        assertEquals(DocPageMapping(isMapped = true, url = null), resolveDocPageMapping(config, "/invalid"))
        assertEquals(
            DocPageMapping(
                isMapped = true,
                url = "https://registry.npmmirror.com/@gkd-kit/docs/0.0.1794925436093/files/.vitepress/dist/guide/index_.md",
            ),
            resolveDocPageMapping(config, "/safe"),
        )
    }

    @Test
    fun rejectsExternalAbsoluteTraversalAndNonMarkdownMappings() {
        val config = DocConfig(
            mirrorBaseUrl = DOC_MIRROR_BASE_URL,
            htmlUrlMap = mapOf(
                "/network-path" to "//attacker.example/payload.md",
                "/absolute" to "https://registry.npmmirror.com/@gkd-kit/docs/0.0.1794925436093/files/.vitepress/dist/payload.md",
                "/traversal" to "../secret.md",
                "/absolute-traversal" to "/../secret.md",
                "/encoded-traversal" to "/%2e%2e/secret.md",
                "/encoded-separator" to "/%2e%2e%2fsecret.md",
                "/query" to "/guide/index_.md?raw=1",
                "/fragment" to "/guide/index_.md#top",
                "/html" to "/guide/index.html",
                "/credentials" to "https://user:secret@registry.npmmirror.com/payload.md",
            ),
        )
        config.htmlUrlMap.keys.forEach { path ->
            assertNull("Unexpected mirror resolution for $path", resolveDocPageUrl(config, path))
        }
    }
}
