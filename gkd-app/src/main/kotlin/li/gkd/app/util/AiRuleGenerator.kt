package li.gkd.app.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import li.gkd.app.app
import li.gkd.app.appScope
import li.gkd.app.data.RawSubscription
import li.gkd.app.data.settings.AiConfig
import li.gkd.app.data.settings.AiEndpointMode
import li.gkd.app.data.settings.AiModel
import li.gkd.app.data.snapshot.SnapshotRepository
import li.gkd.app.data.subscription.SubscriptionRepository
import li.gkd.app.notif.NotificationCatalog
import li.gkd.app.notif.NotificationDispatcher
import li.gkd.app.notif.NotificationPostResult
import li.gkd.app.notif.PostedNotification
import li.gkd.app.store.AppStore.storeFlow
import li.gkd.app.text.UiStrings
import li.gkd.db.Db
import li.gkd.db.LOCAL_SUBS_ID
import java.net.SocketTimeoutException

@Serializable
data class ChatMessage(
    val role: String,
    val content: String,
)

@Serializable
data class ChatRequest(
    val model: String,
    val messages: List<ChatMessage>,
    val temperature: Float = 0f,
    val top_p: Float = 1f,
    val max_tokens: Int = 4096,
    /** 只有需要 SSE 时才写 true；null 时该 key 不出现（json 的 explicitNulls = false），保持旧请求体不变 */
    val stream: Boolean? = null,
)

@Serializable
data class AnthropicMessage(
    val role: String,
    val content: String,
)

@Serializable
data class AnthropicRequest(
    val model: String,
    val messages: List<AnthropicMessage>,
    val temperature: Float = 0f,
    val top_p: Float = 1f,
    val max_tokens: Int = 4096,
    val system: String? = null,
)

/** Responses 端点不接受 top_p，只带 temperature 与 max_output_tokens。 */
@Serializable
data class ResponsesInputMessage(
    val role: String = "user",
    val content: String,
)

@Serializable
data class ResponsesRequest(
    val model: String,
    val input: List<ResponsesInputMessage>,
    val instructions: String? = null,
    val temperature: Float = 0f,
    val max_output_tokens: Int = 4096,
)

object AiRuleGenerator {
    private data class AiGenerateTask(
        val config: AiConfig,
        val snapshot: AiSnapshotInput
    )

    private val scheduler = AiTaskScheduler<AiGenerateTask>(
        appScope,
        onFailure = { e ->
            ToastUtils.toast(UiStrings.ai_more_task_failed(analyzeConnectionError(e)))
            LogUtils.d("AI task failed (" + e.javaClass.simpleName + ")")
        },
    ) { task ->
        withContext(Dispatchers.Default) {
            processRule(task)
        }
    }
    val isGenerating = scheduler.isGenerating
    val pendingCount = scheduler.pendingCount
    private val capabilities = AiCapabilities()
    private var cachedPrompt: String? = null
    private suspend fun loadPrompt(): String = withContext(Dispatchers.IO) {
        cachedPrompt ?: app.assets.open("gkd-rule-generator-prompt.md").bufferedReader().use { it.readText() }
            .also { cachedPrompt = it }
    }

    fun fixApiUrl(url: String, protocol: String): String = AiApiUrls.fixApiUrl(url, protocol)

    fun resolveEndpoint(
        apiUrl: String,
        protocol: String,
        endpointMode: String = AiEndpointMode.CHAT,
    ): String = AiApiUrls.resolveEndpoint(apiUrl, protocol, endpointMode)

    fun resolveModelsEndpoint(apiUrl: String, protocol: String): String =
        AiApiUrls.resolveModelsEndpoint(apiUrl, protocol)

    private fun buildApiEndpoint(config: AiConfig): String = AiApiUrls.buildApiEndpoint(config)

    val PUBLIC_HTTP_HINT: String get() = AiApiUrls.PUBLIC_HTTP_HINT

    fun validateAiConfig(config: AiConfig, requireModel: Boolean = true): String? =
        AiApiUrls.validateAiConfig(config, requireModel)

    /** 只有 Chat Completions 接 SSE：Responses / anthropic 的流式写法不同，一律保持现在的非流式请求。 */
    private val AiConfig.streamChatCompletions: Boolean
        get() = !isAnthropic && endpointMode == AiEndpointMode.CHAT

    private fun buildRequestBody(
        config: AiConfig,
        content: String,
        maxTokensOverride: Int? = null,
        stream: Boolean = false,
    ): String {
        val maxTokens = maxTokensOverride ?: config.maxTokens
        val systemPrompt = config.systemPrompt.trim().takeIf { it.isNotEmpty() }
        // 思考参数由 AiThinkingUtils 按模型名翻译，识别不出或被服务端拒绝过就不发
        val thinkingParams = AiThinkingUtils.buildParams(config, maxTokens)
        val base = when {
            config.isAnthropic -> json.encodeToString(
                AnthropicRequest(
                    model = config.model,
                    messages = listOf(AnthropicMessage("user", content)),
                    // Anthropic 协议思考开启时 temperature 必须为 1，其它值会被拒绝
                    temperature = if (thinkingEnabled(thinkingParams)) 1f else config.temperature,
                    top_p = config.topP,
                    max_tokens = maxTokens,
                    system = systemPrompt,
                )
            )
            config.endpointMode == AiEndpointMode.RESPONSES -> json.encodeToString(
                ResponsesRequest(
                    model = config.model,
                    input = listOf(ResponsesInputMessage(content = content)),
                    instructions = systemPrompt,
                    temperature = config.temperature,
                    max_output_tokens = maxTokens,
                )
            )
            else -> json.encodeToString(
                ChatRequest(
                    model = config.model,
                    messages = listOfNotNull(
                        systemPrompt?.let { ChatMessage("system", it) },
                        ChatMessage("user", content),
                    ),
                    temperature = config.temperature,
                    top_p = config.topP,
                    max_tokens = maxTokens,
                    stream = stream.takeIf { it },
                )
            )
        }
        if (thinkingParams.isEmpty()) return base
        val merged = JsonObject(json.parseToJsonElement(base).jsonObject + thinkingParams)
        return json.encodeToString(JsonObject.serializer(), merged)
    }

    /** 思考是否真的开启：合并的参数里 thinking.type == enabled */
    private fun thinkingEnabled(params: Map<String, JsonElement>): Boolean =
        (params["thinking"] as? JsonObject)?.get("type")?.jsonPrimitive?.content == "enabled"

    fun analyzeConnectionError(e: Throwable): String {
        if (e is AiHttpFailure) return e.localizedHint()
        if (e is SocketTimeoutException || e is TimeoutCancellationException) return UiStrings.ai_more_timeout
        val msg = e.message.orEmpty()
        val lower = msg.lowercase()
        return when {
            lower.contains("model_not_found") || lower.contains("no available") ||
                msg.contains("无可用") || msg.contains("模型不存在") ->
                UiStrings.ai_more_model_unavailable

            lower.contains("401") || lower.contains("403") ||
                lower.contains("unauthorized") || lower.contains("invalid api key") ||
                lower.contains("invalid_api_key") || lower.contains("authentication") ->
                UiStrings.ai_more_auth_failed

            lower.contains("402") || lower.contains("insufficient") ||
                msg.contains("余额不足") || msg.contains("欠费") ->
                UiStrings.ai_more_insufficient_balance

            lower.contains("429") || lower.contains("rate limit") || lower.contains("rate_limit") ||
                msg.contains("限流") || msg.contains("请求过于频繁") ->
                UiStrings.ai_more_rate_limit

            lower.contains("404") || lower.contains("not found") ->
                UiStrings.ai_more_endpoint_not_found

            lower.contains("max_tokens") || lower.contains("max tokens") ->
                UiStrings.ai_more_token_limit

            lower.contains("timeout") || lower.contains("timed out") || msg.contains("超时") ->
                UiStrings.ai_more_timeout

            lower.contains("unable to resolve host") || lower.contains("no address associated") ||
                lower.contains("unknownhost") ->
                UiStrings.ai_more_host_unresolved

            lower.contains("ssl") || lower.contains("certificate") || lower.contains("handshake") ->
                UiStrings.ai_more_certificate_error

            lower.contains("http 5") ->
                UiStrings.ai_more_provider_error

            else -> UiStrings.ai_more_connection_failed
        }
    }

    suspend fun testConnection(config: AiConfig): Result<String> = cancellableResult {
        val effective = config.copy(thinkingRejected = true)
        AiTransport.shared.post(effective, buildRequestBody(effective, "hi", maxTokensOverride = 1))
        "ok"
    }

    suspend fun fetchModels(config: AiConfig): Result<List<AiModel>> = cancellableResult {
        val body = AiTransport.shared.models(config)
        withContext(Dispatchers.Default) { parseModels(body) }
    }

    internal fun parseModels(body: String): List<AiModel> {
        val root = json.parseToJsonElement(body) as? JsonObject ?: error(UiStrings.ai_more_missing_data)
        check(root["error"] == null || root["error"] == JsonNull) { UiStrings.ai_more_missing_data }
        val data = root["data"] as? JsonArray ?: error(UiStrings.ai_more_missing_data)
        val models = data.mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            val id = item["id"].modelText() ?: return@mapNotNull null
            val capabilities = item["capabilities"] as? JsonObject
            val parameters = item["supported_parameters"] as? JsonArray
            val reasoning = item["supports_reasoning"].boolOrNullValue()
                ?: parameters?.mapNotNull { it.modelText() }?.takeIf { it.isNotEmpty() }?.contains("reasoning_effort")
                ?: capabilities?.get("supports_reasoning").boolOrNullValue()
            AiModel(
                modelId = id,
                displayName = item["display_name"].modelText() ?: item["name"].modelText() ?: id,
                contextWindow = item["context_length"].positiveInt()
                    ?: item["context_window"].positiveInt()
                    ?: (item["context_window"] as? JsonObject)?.get("max_input_tokens").positiveInt()
                    ?: capabilities?.get("max_input_tokens").positiveInt()
                    ?: 0,
                reasoning = reasoning,
            )
        }.distinctBy { it.modelId }
        check(data.isEmpty() || models.isNotEmpty()) { UiStrings.ai_more_missing_data }
        return models
    }

    private suspend fun <T> cancellableResult(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    private fun generationConfig(allowWhenAiDisabled: Boolean): AiConfig? {
        val settings = storeFlow.value
        if (!settings.aiEnable && !allowWhenAiDisabled) {
            ToastUtils.toast(UiStrings.ai_more_enable_rules)
            return null
        }
        val config = settings.activeAiProvider()
        if (config == null || !config.usable || !config.enabled ||
            validateAiConfig(config) != null) {
            ToastUtils.toast(UiStrings.ai_more_configure_provider)
            return null
        }
        // Freeze settings at admission: later edits/deletion cannot corrupt queued work.
        return config.copy(headers = config.headers.toList(), models = config.models.toList())
    }

    suspend fun generateRule(
        snapshotId: Long,
        selectedNodeIds: Set<Int> = emptySet(),
        includeAllNodes: Boolean = false,
        allowWhenAiDisabled: Boolean = false,
    ): Boolean {
        currentCoroutineContext().ensureActive()
        val config = generationConfig(allowWhenAiDisabled) ?: return false
        val selection = selectedNodeIds.toSet()
        val snapshot = admitAiInput(onFailure = { error ->
            LogUtils.d("AI input preparation failed (" + error.javaClass.simpleName + ")")
            ToastUtils.toast(UiStrings.ai_more_snapshot_unreadable)
        }) {
            withContext(Dispatchers.IO) {
                AiSnapshotInput.read(SnapshotRepository.snapshotFile(snapshotId), selection, includeAllNodes)
            }
        } ?: return false
        currentCoroutineContext().ensureActive()
        return enqueue(AiGenerateTask(config, snapshot = snapshot))
    }

    private fun enqueue(task: AiGenerateTask): Boolean {
        val accepted = scheduler.enqueue(task)
        ToastUtils.toast(if (accepted) UiStrings.ai_more_queued else UiStrings.ai_more_queue_full)
        return accepted
    }

    private suspend fun processRule(task: AiGenerateTask) {
        val snapshot = requireNotNull(task.snapshot)
        val content = loadPrompt() + "\n" + snapshot.content
        ToastUtils.toast(UiStrings.ai_more_generating, forced = true)
        val candidate = AiRuleCandidate(snapshot.appId)
        repeat(2) {
            val generated = candidate.accept(callAiApi(task.config, content))
            if (generated != null) {
                ToastUtils.toast(saveAiRulesForReview(generated), forced = true)
                return
            }
        }
        ToastUtils.toast(UiStrings.ai_more_validation_failed)
    }

    private suspend fun callAiApi(config: AiConfig, userContent: String): String = withTimeout(180_000) {
        var budget = capabilities.initialBudget(config)
        var incompleteRetry = false
        var truncatedRetry = false
        repeat(8) {
            val effective = config.copy(thinkingRejected = capabilities.get(config).thinkingRejected)
            val reply = try {
                AiTransport.shared.post(effective, buildRequestBody(effective, userContent, budget, effective.streamChatCompletions))
            } catch (e: AiHttpFailure) {
                if (e.thinking && AiThinkingUtils.buildParams(effective, budget).isNotEmpty()) {
                    capabilities.rejectThinking(config)
                    return@repeat
                }
                if (e.tokenLimit && budget > 1) {
                    capabilities.rejectBudget(config, budget)
                    budget = AiTokenBudget.budgetForRejection(budget)
                    return@repeat
                }
                throw e
            }
            capabilities.acceptBudget(config, budget)
            if (reply.interrupted) {
                check(!incompleteRetry) { "AI response interrupted twice" }
                incompleteRetry = true
                return@repeat
            }
            if (reply.truncated) {
                check(!truncatedRetry) { "AI output remains truncated" }
                truncatedRetry = true
                budget = AiTokenBudget.budgetForTruncatedRetry(budget, capabilities.get(config).rejectedBudget)
                    ?: error("AI output exceeds model budget")
                return@repeat
            }
            check(reply.content.isNotBlank()) { "AI response has no text" }
            return@withTimeout reply.content
        }
        error("AI request exceeded retry limit")
    }

    private fun JsonElement?.modelText(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }
        ?.content?.trim()?.takeIf { it.isNotEmpty() && it.none(Char::isISOControl) }
    private fun JsonElement?.positiveInt(): Int? = (this as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 }
    private fun JsonElement?.boolOrNullValue(): Boolean? = (this as? JsonPrimitive)?.booleanOrNull

}

internal suspend fun saveAiRulesForReview(
    generated: RawSubscription,
    updateLocal: suspend ((RawSubscription, Set<Int>) -> RawSubscription) -> Boolean = { transform ->
        SubscriptionRepository.update(LOCAL_SUBS_ID) { current ->
            // Read under the same writer lock as config changes and backup restores. Even a
            // deleted group's override can otherwise attach to a new group before review.
            val reservedKeys = Db.subsAppGroupConfigDao.queryByAppId(LOCAL_SUBS_ID, generated.apps.single().id)
                .first().mapTo(mutableSetOf()) { it.groupKey }
            transform(current, reservedKeys)
        }
    },
    post: (PostedNotification) -> NotificationPostResult = NotificationDispatcher::postWithResult,
): String {
    val app = generated.apps.single()
    var firstGroupKey: Int? = null
    val saved = updateLocal { current, reservedKeys ->
        val oldCount = current.apps.find { it.id == app.id }?.groups?.size ?: 0
        val next = AiRuleImport.merge(current, generated, reservedKeys)
        // The merge appends this batch and may remap a colliding generated key.
        firstGroupKey = next.apps.single { it.id == app.id }.groups[oldCount].key
        next
    }
    check(saved) { "AI rules were not saved" }
    val notice = NotificationCatalog.aiRuleReview(app.id, checkNotNull(firstGroupKey), app.groups.size)
    return if (post(notice) == NotificationPostResult.POSTED) {
        UiStrings.ai_rule_review_saved(app.groups.size)
    } else {
        UiStrings.ai_rule_review_notification_unavailable(app.groups.size, app.id)
    }
}
