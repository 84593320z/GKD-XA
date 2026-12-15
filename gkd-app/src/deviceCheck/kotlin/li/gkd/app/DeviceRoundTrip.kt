package li.gkd.app

import android.net.Uri
import android.os.Looper
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import li.gkd.app.data.RawSubscription
import li.gkd.app.data.backup.BackupManager
import li.gkd.app.data.settings.AiConfig
import li.gkd.app.data.subscription.SubscriptionRepository
import li.gkd.app.data.subscription.SubscriptionResult
import li.gkd.app.util.AiRuleGenerator
import li.gkd.app.util.ChatRequest
import li.gkd.app.util.FolderUtils
import li.gkd.app.util.client
import li.gkd.app.util.keepNullJson
import li.gkd.db.Db
import li.gkd.db.SubsItem

// Shared by debug instrumentation and the opt-in minified app. All requests stay on loopback.
internal fun checkMissingBodyAndAiRoundTrip() = runBlocking {
    withTimeout(120_000) { appRuntimeReady.await() }
    SubscriptionRepository.awaitSnapshot()
    withContext(Dispatchers.Main) { check(Looper.getMainLooper() == Looper.myLooper()) }
    val id = 9_000_000L + System.currentTimeMillis() % 1_000_000
    val path = "subscription/$id.json"
    val available = AtomicBoolean(false)
    val attempts = AtomicInteger()
    val model = "device-test"
    val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
        install(ContentNegotiation) { json(keepNullJson) }
        routing {
            get("/subscription") {
                attempts.incrementAndGet()
                if (available.get()) call.respond(RawSubscription(id, "recovered", 12))
                else call.respond(HttpStatusCode.ServiceUnavailable)
            }
            get("/v1/models") {
                call.respondText("""{"data":[{"id":"$model"}]}""", ContentType.Application.Json)
            }
            post("/v1/chat/completions") {
                val request = call.receive<ChatRequest>()
                check(request.model == model && request.messages.last().content == "hi")
                call.respondText(
                    """{"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}]}""",
                    ContentType.Application.Json,
                )
            }
        }
    }.start(wait = false)
    try {
        val base = "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}"
        val url = "$base/subscription"
        val item = SubsItem(id = id, order = 1, updateUrl = url, enable = true)
        check(Db.subsItemDao.insertOrIgnore(item).single() != -1L)
        try {
            var incomplete = 0
            val archive = BackupManager.exportData { incomplete = it }
            try {
                check(incomplete > 0)
                ZipFile(archive).use { zip ->
                    checkNotNull(zip.getEntry("backup-warning.txt"))
                    check(zip.getEntry(path) == null)
                }
                check(SubscriptionRepository.delete(id) is SubscriptionResult.Success)
                checkNotNull(BackupManager.importWithConsent(Uri.fromFile(archive), { true }, { false }))
            } finally {
                FolderUtils.deleteSharedFile(archive)
            }
            check(attempts.get() > 0) { "No recovery request after import" }
            val pending = Db.subsItemDao.queryAll().single { it.id == id }
            check(!pending.enable)
            check(pending.updateUrl == url)
            check(SubscriptionRepository.awaitSnapshot().subscriptions.getValue(id).version < 0)
            check(!BackupManager.captureEntries().containsKey(path))
            available.set(true)
            val result = SubscriptionRepository.addOrModifyRemote(url, oldItem = pending)
            check(result is SubscriptionResult.Success) { "Manual refresh failed" }
            check(SubscriptionRepository.awaitSnapshot().subscriptions.getValue(id).version == 12)
            check(!Db.subsItemDao.queryAll().single { it.id == id }.enable)
            check(BackupManager.captureEntries().containsKey(path))
            check(client.get(url).body<RawSubscription>().id == id)
            val config = AiConfig(apiUrl = "$base/v1", apiKey = "fixture", model = model)
            check(AiRuleGenerator.fetchModels(config).getOrThrow().single().modelId == model)
            check(AiRuleGenerator.testConnection(config).getOrThrow() == "ok")
        } finally {
            SubscriptionRepository.delete(id)
        }
    } finally {
        server.stop(100, 1_000)
    }
}
