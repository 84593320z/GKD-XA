package li.gkd.app.util

import java.io.IOException
import java.lang.reflect.Proxy

import okhttp3.Interceptor
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PublicHttpUrlPolicyTest {
    @Test
    fun upgradesPublicHttpToHttpsAndPreservesUrlParts() {
        assertEquals(
            "https://images.example.test/photo.png?width=640#preview",
            PublicHttpUrlPolicy.upgradePublicHttpToHttpsOrKeepPrivate(
                "http://images.example.test/photo.png?width=640#preview",
            ),
        )
        assertEquals(
            "https://images.example.test/photo.png",
            PublicHttpUrlPolicy.upgradePublicHttpToHttpsOrKeepPrivate("http://images.example.test:80/photo.png"),
        )
        assertEquals(
            "https://images.example.test/photo.png",
            PublicHttpUrlPolicy.upgradePublicHttpToHttpsOrKeepPrivate("HTTP://images.example.test/photo.png"),
        )
    }

    @Test
    fun upgradesNumericIpv4ShorthandImageUrlsToHttps() {
        assertEquals(
            "https://134744072/photo.png",
            PublicHttpUrlPolicy.upgradePublicHttpToHttpsOrKeepPrivate("http://134744072/photo.png"),
        )
        assertEquals(
            "https://0x08080808/photo.png",
            PublicHttpUrlPolicy.upgradePublicHttpToHttpsOrKeepPrivate("http://0x08080808/photo.png"),
        )
    }

    @Test
    fun retainsLiteralPrivateHttpAndExistingHttps() {
        assertEquals(
            "http://127.0.0.1:3000/photo.png",
            PublicHttpUrlPolicy.upgradePublicHttpToHttpsOrKeepPrivate("http://127.0.0.1:3000/photo.png"),
        )
        assertEquals(
            "http://192.168.1.25/photo.png",
            PublicHttpUrlPolicy.upgradePublicHttpToHttpsOrKeepPrivate("http://192.168.1.25/photo.png"),
        )
        listOf(
            "http://nas.local/photo.png",
            "http://nas.lan/photo.png",
            "http://dns.home.arpa/photo.png",
            "http://rules/photo.png",
        ).forEach { localUrl ->
            assertEquals(localUrl, PublicHttpUrlPolicy.upgradePublicHttpToHttpsOrKeepPrivate(localUrl))
        }
        assertEquals(
            "https://images.example.test/photo.png",
            PublicHttpUrlPolicy.upgradePublicHttpToHttpsOrKeepPrivate("https://images.example.test/photo.png"),
        )
    }

    @Test
    fun rejectsMalformedUnsupportedAndCredentialedUrls() {
        assertNull(PublicHttpUrlPolicy.upgradePublicHttpToHttpsOrKeepPrivate("not a URL"))
        assertNull(PublicHttpUrlPolicy.upgradePublicHttpToHttpsOrKeepPrivate("ftp://images.example.test/photo.png"))
        assertNull(PublicHttpUrlPolicy.upgradePublicHttpToHttpsOrKeepPrivate("http://"))
        assertNull(
            PublicHttpUrlPolicy.upgradePublicHttpToHttpsOrKeepPrivate(
                "http://user:secret@images.example.test/photo.png",
            ),
        )
    }

    @Test
    fun rejectsPublicHttpRedirectHopAndKeepsPrivateHttpAllowed() {
        val httpsRequest = Request.Builder()
            .url("https://images.example.test/preview")
            .build()
        // OkHttp resolves a Location before dispatching the redirected network request.
        val redirectedRequest = httpsRequest.newBuilder()
            .url(requireNotNull(httpsRequest.url.resolve("http://cdn.example.test/photo.png")))
            .build()
        val interceptor = PublicHttpUrlPolicy.networkInterceptor()
        val publicRedirectChain = RecordingInterceptorChain(redirectedRequest)

        try {
            interceptor.intercept(publicRedirectChain.chain)
            fail("Public HTTP redirect was followed")
        } catch (_: IOException) {
            assertFalse(publicRedirectChain.proceeded)
        }

        val privateChain = RecordingInterceptorChain(
            Request.Builder().url("http://192.168.1.25/photo.png").build(),
        )
        try {
            interceptor.intercept(privateChain.chain)
            fail("Stub chain should stop after the allowed request")
        } catch (error: IOException) {
            assertEquals("proceeded", error.message)
        }
        assertTrue(privateChain.proceeded)

        listOf(
            "http://nas.local/photo.png",
            "http://nas.lan/photo.png",
            "http://dns.home.arpa/photo.png",
            "http://rules/photo.png",
        ).forEach { localUrl ->
            val localRedirectChain = RecordingInterceptorChain(
                httpsRequest.newBuilder()
                    .url(requireNotNull(httpsRequest.url.resolve(localUrl)))
                    .build(),
            )
            try {
                interceptor.intercept(localRedirectChain.chain)
                fail("Stub chain should stop after an allowed local redirect")
            } catch (error: IOException) {
                assertEquals("proceeded", error.message)
            }
            assertTrue("$localUrl should remain allowed", localRedirectChain.proceeded)
        }
    }

    private class RecordingInterceptorChain(
        private val initialRequest: Request,
    ) {
        var proceeded = false
            private set

        val chain: Interceptor.Chain = Proxy.newProxyInstance(
            Interceptor.Chain::class.java.classLoader,
            arrayOf(Interceptor.Chain::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "request" -> initialRequest
                "proceed" -> {
                    proceeded = true
                    throw IOException("proceeded")
                }
                else -> error("Unexpected network interceptor chain call: ${method.name}")
            }
        } as Interceptor.Chain
    }
}
