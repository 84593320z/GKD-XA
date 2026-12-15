package li.gkd.app.data.subscription

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class SubscriptionHttpGuardTest {
    @Test fun rejectsPublicHttpRedirectBeforeDispatch() = runBlocking {
        val requests = mutableListOf<String>()
        HttpClient(MockEngine { request ->
            requests += request.url.toString()
            if (requests.size == 1) {
                respond(
                    content = "",
                    status = HttpStatusCode.MovedPermanently,
                    headers = headersOf(HttpHeaders.Location, "http://cdn.example/subs.json"),
                )
            } else {
                respond("rules from cleartext")
            }
        }) {
            followRedirects = true
        }.use { client ->
            try {
                client.downloadSubscriptionTextBounded("http://nas.local/subs.json")
                fail("Public HTTP redirect response was accepted")
            } catch (error: IOException) {
                assertEquals("Subscription response used public HTTP", error.message)
            }
        }
        assertEquals(
            listOf("http://nas.local/subs.json"),
            requests,
        )
    }

    @Test fun rejectsPublicHttpRedirectFromTrustedHttpsBeforeDispatch() = runBlocking {
        val requests = mutableListOf<String>()
        HttpClient(MockEngine { request ->
            requests += request.url.toString()
            respond(
                content = "",
                status = HttpStatusCode.MovedPermanently,
                headers = headersOf(HttpHeaders.Location, "http://cdn.example/subs.json"),
            )
        }) {
            install(HttpRedirect) {
                allowHttpsDowngrade = true
            }
        }.use { client ->
            try {
                client.downloadSubscriptionTextBounded("https://rules.example/subs.json")
                fail("Public HTTP redirect from trusted HTTPS was accepted")
            } catch (error: IOException) {
                assertEquals("Subscription response used public HTTP", error.message)
            }
        }
        assertEquals(
            listOf("https://rules.example/subs.json"),
            requests,
        )
    }

    @Test fun rejectsPublicHttpInitialUrlBeforeDispatch() = runBlocking {
        val requests = mutableListOf<String>()
        HttpClient(MockEngine { request ->
            requests += request.url.toString()
            respond("public HTTP request should not be sent")
        }).use { client ->
            try {
                client.downloadSubscriptionTextBounded("http://cdn.example/subs.json")
                fail("Public HTTP initial request was dispatched")
            } catch (error: IOException) {
                assertEquals("Subscription response used public HTTP", error.message)
            }
        }
        assertEquals(emptyList<String>(), requests)
    }

    @Test fun allowsPrivateLanHttpRedirects() = runBlocking {
        val requests = mutableListOf<String>()
        HttpClient(MockEngine { request ->
            requests += request.url.toString()
            if (requests.size == 1) {
                respond(
                    content = "",
                    status = HttpStatusCode.MovedPermanently,
                    headers = headersOf(HttpHeaders.Location, "http://router.lan/rules.json"),
                )
            } else {
                respond("lan rules")
            }
        }) {
            followRedirects = true
        }.use { client ->
            assertEquals("lan rules", client.downloadSubscriptionTextBounded("http://nas.local/subs.json"))
        }
        assertEquals(
            listOf("http://nas.local/subs.json", "http://router.lan/rules.json"),
            requests,
        )
    }
}
