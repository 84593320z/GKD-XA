package li.gkd.app.service

import android.util.Log
import androidx.lifecycle.lifecycleScope
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.CallFailed
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.origin
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.combine
import li.gkd.app.util.readBoundedBytes
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import li.gkd.app.text.UiStrings
import li.gkd.app.ui.share.logUiError
import li.gkd.app.ui.share.safeUiErrorMessage
import li.gkd.app.a11y.A11yRuntime
import li.gkd.app.appScope
import li.gkd.app.data.AppInfo
import li.gkd.app.data.DeviceInfo
import li.gkd.app.data.GkdAction
import li.gkd.app.data.RawSubscription
import li.gkd.app.data.RpcError
import li.gkd.db.SubsItem
import li.gkd.app.data.selfAppInfo
import li.gkd.app.notif.NotificationCatalog
import li.gkd.app.store.AppStore.storeFlow
import li.gkd.db.LOCAL_HTTP_SUBS_ID
import li.gkd.app.util.LogUtils
import li.gkd.app.app
import li.gkd.app.snapshot.SnapshotCapture
import li.gkd.app.snapshot.SnapshotCaptureMode
import li.gkd.app.util.AiRuleGenerator
import li.gkd.app.data.snapshot.SnapshotRepository
import li.gkd.app.data.subscription.SubscriptionRepository
import li.gkd.app.util.NetworkUtils
import li.gkd.app.util.keepNullJson
import li.gkd.app.util.launchLogged
import li.gkd.app.util.mapState
import li.gkd.app.util.IntentUtils
import li.gkd.app.util.ToastUtils.toast
import java.io.ByteArrayOutputStream


internal const val MAX_SNAPSHOT_SUMMARY_COUNT = 100
internal const val MAX_SNAPSHOT_SUMMARY_BYTES = 2 * 1024 * 1024
internal const val GENERIC_HTTP_ERROR = "设备操作失败"

internal suspend fun boundedSnapshotSummaryJson(
    ids: List<Long>,
    maxCount: Int = MAX_SNAPSHOT_SUMMARY_COUNT,
    maxBytes: Int = MAX_SNAPSHOT_SUMMARY_BYTES,
    onUnreadable: (Long, Exception) -> Unit = { _, _ -> },
    load: suspend (Long) -> JsonObject?,
): ByteArray {
    require(maxCount >= 0 && maxBytes >= 2)
    val output = ByteArrayOutputStream(minOf(8192, maxBytes))
    output.write('['.code)
    for (index in 0 until minOf(ids.size, maxCount)) {
        if (output.size() >= maxBytes - 1) break
        val id = ids[index]
        val item = try {
            load(id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            onUnreadable(id, error)
            null
        } ?: continue
        val encoded = keepNullJson.encodeToString(JsonObject.serializer(), item).encodeToByteArray()
        val comma = output.size() > 1
        val remaining = maxBytes - output.size() - 1 - (if (comma) 1 else 0)
        if (encoded.size > remaining) continue
        if (comma) output.write(','.code)
        output.write(encoded)
    }
    output.write(']'.code)
    return output.toByteArray()
}

internal fun genericDebugRpcError() = RpcError(message = GENERIC_HTTP_ERROR, unknown = true)

class HttpService : LifecycleHookService() {
    val httpServerPortFlow by lazy {
        storeFlow.mapState(lifecycleScope) { s -> s.httpServerPort }
    }
    init {
        useLogLifecycle()
        useServicePresence(
            stateFlow = isRunning,
            name = UiStrings.http_service_compact_label,
        )
        useStopServiceReceiver()
        onDestroyed {
            sessionFlow.value = null
            allowLanFlow.value = false
            if (storeFlow.value.autoClearMemorySubs) {
                appScope.launchLogged(Dispatchers.IO) {
                    SubscriptionRepository.delete(LOCAL_HTTP_SUBS_ID)
                }
            }
        }
        onCreated {
            NotificationCatalog.http(httpServerPortFlow.value).startForeground()
            var startedOnce = false
            lifecycleScope.launchLogged(Dispatchers.IO) {
                combine(httpServerPortFlow, allowLanFlow) { port, lan -> port to lan }
                    .collectLatest { (port, lan) ->
                    if (!NetworkUtils.isPortAvailable(port)) {
                        toast(UiStrings.http_port_occupied(port))
                        stopSelf()
                        return@collectLatest
                    }
                    val localNetworkIps = if (lan) NetworkUtils.getIpAddressInLocalNetwork() else emptyList()
                    val session = DebugHttpSession(
                        port, setOf("127.0.0.1", "localhost") + localNetworkIps,
                        nanoTime = android.os.SystemClock::elapsedRealtimeNanos,
                    )
                    val server = try {
                        createServer(port, if (lan) "0.0.0.0" else "127.0.0.1", session).apply { start() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logUiError("start HTTP service", e)
                        toast(UiStrings.http_service_start_failed(safeUiErrorMessage(e)))
                        stopSelf()
                        return@collectLatest
                    }
                    httpServerFlow.value = server
                    sessionFlow.value = session
                    localNetworkIpsFlow.value = localNetworkIps
                    NotificationCatalog.http(port, localNetworkIps).startForeground()
                    if (startedOnce) {
                        toast(UiStrings.http_service_restart_success)
                    }
                    startedOnce = true
                    try {
                        delay(30 * 60_000L)
                        stopSelf()
                    } finally {
                        sessionFlow.compareAndSet(session, null)
                        httpServerFlow.compareAndSet(server, null)
                        server.stop()
                    }
                }
            }
        }
    }

    companion object {
        private val sessionFlow = MutableStateFlow<DebugHttpSession?>(null)
        val allowLanFlow = MutableStateFlow(false)
        fun sessionUrl(host: String, port: Int): String? {
            val session = sessionFlow.value ?: return null
            if (session.port != port) return null
            val authority = if (host.contains(':')) "[$host]:$port" else "$host:$port"
            return "http://$authority/#token=" + session.token
        }
        fun sessionToken(): String? = sessionFlow.value?.token
        val httpServerFlow: StateFlow<ServerType?>
            field = MutableStateFlow(null)
        val isRunning: StateFlow<Boolean>
            field = MutableStateFlow(false)
        val localNetworkIpsFlow: StateFlow<List<String>>
            field = MutableStateFlow(emptyList())
        fun stop() = IntentUtils.stopServiceByClass(HttpService::class)
        fun start() = IntentUtils.startForegroundServiceByClass(HttpService::class)

    }
}

typealias ServerType = EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>


@Serializable
data class RpcOk(
    val message: String? = null,
)

@Serializable
data class ReqId(
    val id: Long,
)

@Serializable
data class ServerInfo(
    val device: DeviceInfo = DeviceInfo(),
    val gkdAppInfo: AppInfo = selfAppInfo
)

fun clearHttpSubs() {
    // 如果 app 被直接在任务列表划掉, HTTP订阅会没有清除, 所以在后续的第一次启动时清除
    if (HttpService.isRunning.value) return
    appScope.launchLogged {
        delay(1000)
        if (storeFlow.value.autoClearMemorySubs) {
            SubscriptionRepository.delete(LOCAL_HTTP_SUBS_ID)
        }
    }
}

private val httpSubsItem = SubsItem(
    id = LOCAL_HTTP_SUBS_ID,
    order = -1,
    enableUpdate = false,
)

private fun createServer(port: Int, host: String, session: DebugHttpSession) = embeddedServer(CIO, port, host) {
    install(debugHttpSecurity(session))
    install(getKtorErrorPlugin())
    install(ContentNegotiation) { json(keepNullJson) }
    val consoleHtml = app.assets.open("debug-console.html").bufferedReader().use { it.readText() }
    routing {
        get("/") {
            call.response.header("Content-Security-Policy", "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; img-src blob:; base-uri 'none'; form-action 'none'; frame-ancestors 'none'")
            call.respondText(consoleHtml, ContentType.Text.Html)
        }
        post("/session") {
            call.response.header(HttpHeaders.SetCookie, "${DebugHttpSession.COOKIE}=${session.token}; Path=/; HttpOnly; SameSite=Strict; Max-Age=1800")
            call.respond(HttpStatusCode.NoContent)
        }
        route("/api") {
            post("/getServerInfo") { call.respond(ServerInfo()) }
            post("/getSnapshot") {
                val data = keepNullJson.decodeFromString<ReqId>(call.readDebugBody())
                val fp = SnapshotRepository.snapshotFile(data.id)
                if (!fp.exists()) {
                    throw RpcError(UiStrings.snapshot_not_found)
                }
                call.respondFile(fp)
            }
            post("/getScreenshot") {
                val data = keepNullJson.decodeFromString<ReqId>(call.readDebugBody())
                val fp = SnapshotRepository.screenshotFile(data.id)
                if (!fp.exists()) {
                    throw RpcError(UiStrings.screenshot_not_found)
                }
                call.respondFile(fp)
            }
            post("/captureSnapshot") {
                val snapshot = SnapshotCapture.capture()
                SnapshotCaptureMode.AUTOMATIC.run(
                    capture = { snapshot.id },
                    aiEnabled = storeFlow.value.aiEnable,
                    generate = { id, bypass -> AiRuleGenerator.generateRule(id, allowWhenAiDisabled = bypass) },
                )
                call.respond(snapshot)
            }
            post("/getSnapshots") {
                val ids = SnapshotRepository.queryRecentSnapshotIds(MAX_SNAPSHOT_SUMMARY_COUNT)
                val response = boundedSnapshotSummaryJson(ids, onUnreadable = { id, error ->
                    LogUtils.d("跳过无法读取的快照摘要", id, error::class.simpleName)
                }) { id ->
                    SnapshotRepository.getMinSnapshot(id, MAX_SNAPSHOT_SUMMARY_BYTES.toLong())
                }
                call.respondBytes(response, ContentType.Application.Json)
            }
            post("/deleteSnapshot") {
                val data = keepNullJson.decodeFromString<ReqId>(call.readDebugBody())
                val allSnapshots = SnapshotRepository.snapshots().first()
                val snapshot = allSnapshots.find { it.id == data.id }
                if (snapshot != null) {
                    SnapshotRepository.delete(snapshot)
                    call.respond(RpcOk(UiStrings.snapshot_delete_success))
                } else {
                    throw RpcError(UiStrings.snapshot_missing_or_deleted)
                }
            }
            post("/updateSubscription") {
                val subscription =
                    RawSubscription.parse(call.readDebugBody(), json5 = false)
                        .copy(
                            id = LOCAL_HTTP_SUBS_ID,
                            name = UiStrings.subscription_memory,
                            version = 0,
                            author = "@gkd-kit/inspect"
                        )
                SubscriptionRepository.saveWithItem(subscription, httpSubsItem)
                call.respond(RpcOk())
            }
            post("/execSelector") {
                val gkdAction = keepNullJson.decodeFromString<GkdAction>(call.readDebugBody())
                call.respond(A11yRuntime.execAction(gkdAction))
            }
        }
    }
}

private suspend fun io.ktor.server.application.ApplicationCall.readDebugBody(): String =
    withTimeout(15_000) {
        receiveChannel().readBoundedBytes(DebugHttpSession.MAX_REQUEST_BYTES).toString(Charsets.UTF_8)
    }

private fun getKtorErrorPlugin() = createApplicationPlugin(name = "KtorErrorPlugin") {
    onCall { call ->
        if (call.request.uri == "/" || call.request.uri.startsWith("/api/")) {
            Log.d("Ktor", "onCall: ${call.request.origin.remoteAddress} -> ${call.request.uri}")
        }
    }
    on(CallFailed) { call, cause ->
        when (cause) {
            is RpcError -> {
                // 主动抛出的错误
                LogUtils.d(call.request.uri, cause.message)
                call.respond(cause)
            }

            is CancellationException -> throw cause

            is Exception -> {
                // Unknown exceptions can contain local paths or request data.
                LogUtils.d(call.request.uri, cause::class.simpleName ?: "unknown")
                call.respond(genericDebugRpcError())
            }

            else -> {
                cause.printStackTrace()
            }
        }
    }
}
