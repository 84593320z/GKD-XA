package li.gkd.app.feature.settings.ai

import li.gkd.app.data.settings.AiConfig
import li.gkd.app.data.settings.AiEndpointMode
import li.gkd.app.data.settings.AiHeader
import li.gkd.app.data.settings.AiModel
import li.gkd.app.data.settings.SettingsStore
import li.gkd.app.data.settings.newAiProviderId
import li.gkd.app.store.AppStore
import li.gkd.app.store.AppStore.storeFlow
import li.gkd.app.text.UiStrings
import li.gkd.app.util.AiProtocolOption
import li.gkd.app.util.AiRuleGenerator
import li.gkd.app.util.findOption
import java.util.UUID

/** 列表页角标用的协议简述。 */
val AiConfig.protocolLabel: String
    get() = AiProtocolOption.objects.findOption(protocol).label +
            if (isAnthropic) "" else " · ${AiEndpointMode.labels[endpointMode] ?: endpointMode}"

/** 编辑中的一行自定义请求头。 */
data class AiHeaderDraft(
    val key: String = UUID.randomUUID().toString(),
    val name: String = "",
    val value: String = "",
)

/**
 * 服务商编辑草稿：数字以文本保存，避免输入中途（如 "0."）被丢弃；
 * 已保存的模型由模型页维护。新建或切换连接时，测试返回的模型暂存到保存为止。
 */
data class AiProviderDraft(
    val id: String = "",
    val name: String = "",
    val protocol: String = "openai",
    val endpointMode: String = AiEndpointMode.CHAT,
    val apiUrl: String = "",
    val apiKey: String = "",
    val model: String = "",
    val anthropicVersion: String = AiConfig.DEFAULT_ANTHROPIC_VERSION,
    val systemPrompt: String = "",
    val enabled: Boolean = true,
    val temperature: String = "0",
    val topP: String = "1",
    val maxTokens: String = "4096",
    val headers: List<AiHeaderDraft> = emptyList(),
    val pendingModels: List<AiModel> = emptyList(),
) {
    val isAnthropic get() = protocol == "anthropic"

    val paramSummary: String
        get() = "Temperature $temperature · Top P $topP · Max Tokens $maxTokens"

    /** 返回 null 表示合法；否则是给用户的提示。 */
    fun validationError(): String? {
        if (name.isBlank()) return UiStrings.ai_provider_name_required
        // 地址/协议/Key 的细查交给 AiRuleGenerator.validateAiConfig（与 plus 的预检口径一致）：
        // 格式问题 fixApiUrl 会自动修正，这里只拦改不了的（Azure 路径、协议错配、智谱 v3 等）。
        // 模型名不查：新建服务商是先保存、再去「模型」页签拉取选择的。
        val configError = AiRuleGenerator.validateAiConfig(
            AiConfig(
                protocol = protocol,
                endpointMode = endpointMode,
                apiUrl = apiUrl,
                apiKey = apiKey,
                model = model,
            ),
            requireModel = false,
        )
        if (configError != null) {
            return configError
        }
        headers.forEach { header ->
            val name = header.name.trim()
            if (name.isNotEmpty() && header.value.isBlank()) return UiStrings.ai_provider_header_value_required(name)
            if (name.isEmpty() && header.value.isNotEmpty()) return UiStrings.ai_provider_header_name_required
        }
        val temp = temperature.toFloatOrNull() ?: return UiStrings.ai_provider_temperature_invalid
        val sampling = topP.toFloatOrNull() ?: return UiStrings.ai_provider_top_p_invalid
        val tokens = maxTokens.toIntOrNull() ?: return UiStrings.ai_provider_max_tokens_invalid
        if (temp !in 0f..2f || sampling !in 0f..1f || tokens !in 1..MAX_TOKENS_LIMIT) {
            return UiStrings.ai_provider_generation_out_of_range(MAX_TOKENS_LIMIT)
        }
        return null
    }

    // Connection checks must also work while a generation parameter is mid-edit (e.g. "0.").
    private fun connection(base: AiConfig = AiConfig(id = id)): AiConfig = base.copy(
        protocol = protocol,
        endpointMode = if (isAnthropic) AiEndpointMode.CHAT else endpointMode,
        apiUrl = apiUrl.trim().trimEnd('/'),
        apiKey = apiKey.trim(),
        anthropicVersion = anthropicVersion.trim().ifBlank { AiConfig.DEFAULT_ANTHROPIC_VERSION },
        headers = headers.filter { it.name.isNotBlank() }.map { AiHeader(it.name.trim(), it.value.trim()) },
    )

    internal fun matches(request: AiConfig): Boolean = connection().sameModelTarget(request)

    internal fun sameTarget(other: AiProviderDraft): Boolean = connection().sameModelTarget(other.connection())

    internal fun edit(transform: (AiProviderDraft) -> AiProviderDraft): AiProviderDraft {
        val next = transform(this)
        return if (pendingModels.isEmpty() || next.matches(connection())) next
        else next.copy(pendingModels = emptyList())
    }

    /** Keep the model tab's current selection and merge any unsaved results into its latest list. */
    fun toProvider(base: AiConfig): AiConfig = connection(base).copy(
        name = name.trim(),
        models = if (pendingModels.isEmpty()) base.models else mergeAiModels(base.models, pendingModels).first,
        systemPrompt = systemPrompt.trim(),
        enabled = enabled,
        temperature = temperature.toFloat(),
        topP = topP.toFloat(),
        maxTokens = maxTokens.toInt(),
    )

    companion object {
        const val MAX_TOKENS_LIMIT = 128000

        fun of(config: AiConfig) = AiProviderDraft(
            id = config.id,
            name = config.name,
            protocol = config.protocol,
            endpointMode = config.endpointMode,
            apiUrl = config.apiUrl,
            apiKey = config.apiKey,
            model = config.model,
            anthropicVersion = config.anthropicVersion,
            systemPrompt = config.systemPrompt,
            enabled = config.enabled,
            temperature = trimFloat(config.temperature),
            topP = trimFloat(config.topP),
            maxTokens = config.maxTokens.toString(),
            headers = config.headers.map { AiHeaderDraft(name = it.name, value = it.value) },
        )

        fun new(protocol: String) = AiProviderDraft(
            protocol = protocol,
            name = if (protocol == "anthropic") "Anthropic" else UiStrings.ai_provider_openai_compatible,
            apiUrl = if (protocol == "anthropic") "https://api.anthropic.com" else "",
        )

        private fun trimFloat(value: Float) =
            if (value % 1f == 0f) value.toInt().toString() else value.toString()
    }
}

internal typealias AiStoreMutation =
    ((SettingsStore) -> SettingsStore) -> Pair<SettingsStore, SettingsStore>?

internal typealias AiProviderSnapshotMutation =
    (String, (AiConfig) -> AiConfig) -> Pair<AiConfig, AiConfig>?

/** 服务商列表的唯一写入口。 */
object AiProviders {
    internal fun add(config: AiConfig, update: AiStoreMutation = AppStore::tryUpdateAiProviders): String? {
        val id = config.id.ifBlank { newAiProviderId() }
        val provider = config.copy(id = id)
        val (before, after) = update { store ->
            if (store.aiProviders.any { it.id == id }) return@update store
            store.copy(
                aiProviders = store.aiProviders + provider,
                aiActiveProviderId = store.aiActiveProviderId.ifBlank { id },
            )
        } ?: return null
        return id.takeIf { before.aiProviders.none { it.id == id } && provider in after.aiProviders }
    }

    fun find(id: String): AiConfig? = currentAiProvider(id)

    /**
     * 思考参数被拒的降级标记只对「当时的模型+端点」有效：用户换了模型、地址、协议或
     * 端点模式后必须清零重试，否则一次误判会让该服务商永远不再发送思考参数。
     */
    private fun AiConfig.clearedIfTargetChanged(old: AiConfig): AiConfig =
        if (
            thinkingRejected &&
            (model != old.model || apiUrl != old.apiUrl ||
                protocol != old.protocol || endpointMode != old.endpointMode)
        ) {
            copy(thinkingRejected = false)
        } else {
            this
        }

    internal fun remove(expected: AiConfig, update: AiStoreMutation = AppStore::tryUpdateAiProviders): Boolean {
        val (before, after) = update { store ->
            val current = store.aiProviders.firstOrNull { it.id == expected.id }
            if (current == null || !current.sameModelTarget(expected)) return@update store
            val rest = store.aiProviders.filterNot { it.id == expected.id }
            store.copy(
                aiProviders = rest,
                aiActiveProviderId = store.aiActiveProviderId.takeIf { active ->
                    rest.any { it.id == active && it.enabled }
                } ?: rest.firstOrNull { it.enabled }?.id.orEmpty(),
            )
        } ?: return false
        return before.aiProviders.any { it.sameModelTarget(expected) } &&
            after.aiProviders.none { it.id == expected.id }
    }

    internal fun setActive(expected: AiConfig, update: AiStoreMutation = AppStore::tryUpdateAiProviders): Boolean {
        val (_, after) = update { store ->
            if (store.aiProviders.any { it.enabled && it.sameModelTarget(expected) }) {
                store.copy(aiActiveProviderId = expected.id)
            } else {
                store
            }
        } ?: return false
        return after.aiActiveProviderId == expected.id &&
            after.aiProviders.any { it.enabled && it.sameModelTarget(expected) }
    }

    internal fun mutateWithSnapshots(id: String, transform: (AiConfig) -> AiConfig): Pair<AiConfig, AiConfig>? =
        mutateWithSnapshots(id, transform, AppStore::tryUpdateAiProviders)

    internal fun mutateWithSnapshots(
        id: String,
        transform: (AiConfig) -> AiConfig,
        update: AiStoreMutation,
    ): Pair<AiConfig, AiConfig>? {
        val (before, after) = update { store -> updateProvider(store, id, transform) } ?: return null
        val original = before.aiProviders.firstOrNull { it.id == id } ?: return null
        val written = after.aiProviders.firstOrNull { it.id == id } ?: return null
        return original to written
    }

    private fun updateProvider(
        store: SettingsStore,
        id: String,
        transform: (AiConfig) -> AiConfig,
    ) = store.copy(
        aiProviders = store.aiProviders.map {
            if (it.id == id) transform(it).clearedIfTargetChanged(it) else it
        },
    )
}

/** 远端拉回来的模型按 id 合并，手动添加与填写的模型元数据不被覆盖掉。 */
fun mergeAiModels(current: List<AiModel>, remote: List<AiModel>): Pair<List<AiModel>, Int> {
    var added = 0
    val merged = linkedMapOf<String, AiModel>()
    current.forEach { merged.putIfAbsent(it.modelId, it) }
    remote.forEach { model ->
        val local = merged[model.modelId]
        if (local != null) {
            merged[model.modelId] = local.copy(
                displayName = if (local.displayName.isBlank() || local.displayName == local.modelId) model.displayName else local.displayName,
                contextWindow = local.contextWindow.takeIf { it > 0 } ?: model.contextWindow,
                reasoning = local.reasoning ?: model.reasoning,
            )
        } else {
            merged[model.modelId] = model
            added++
        }
    }
    return merged.values.toList() to added
}

internal fun AiConfig.sameModelTarget(other: AiConfig): Boolean =
    id == other.id && protocol == other.protocol && endpointMode == other.endpointMode &&
        apiUrl.trim().trimEnd('/') == other.apiUrl.trim().trimEnd('/') && apiKey == other.apiKey &&
        anthropicVersion == other.anthropicVersion && headers == other.headers

private fun currentAiProvider(id: String): AiConfig? = storeFlow.value.aiProviders.firstOrNull { it.id == id }

internal fun AiConfig.selectModelIfCurrent(rendered: AiConfig, modelId: String): AiConfig =
    if (sameModelTarget(rendered) && models.any { it.modelId == modelId }) copy(model = modelId) else this

internal fun selectAiModel(
    provider: AiConfig,
    modelId: String,
    mutate: AiProviderSnapshotMutation = AiProviders::mutateWithSnapshots,
): Boolean {
    val (_, after) = mutate(provider.id) { it.selectModelIfCurrent(provider, modelId) } ?: return false
    return after.sameModelTarget(provider) && after.model == modelId && after.models.any { it.modelId == modelId }
}

/** An editor may only write while the provider is still the connection from which it was opened. */
internal fun saveAiProviderDraft(
    expected: AiConfig,
    draft: AiProviderDraft,
    mutate: AiProviderSnapshotMutation = AiProviders::mutateWithSnapshots,
): AiConfig? {
    if (draft.id != expected.id) return null
    val (before, written) = mutate(expected.id) { latest ->
        if (latest.sameModelTarget(expected)) draft.toProvider(latest) else latest
    } ?: return null
    val desired = draft.toProvider(before)
    return written.takeIf { before.sameModelTarget(expected) && it.sameModelTarget(desired) }
}

/** The confirmed IDs stay fixed while the model list can change underneath a dialog. */
internal fun deleteAiModels(
    provider: AiConfig,
    ids: Set<String>,
    mutate: AiProviderSnapshotMutation = AiProviders::mutateWithSnapshots,
): Int? {
    val snapshots = mutate(provider.id) { latest ->
        if (!latest.sameModelTarget(provider)) latest
        else latest.copy(
            models = latest.models.filterNot { it.modelId in ids },
            model = latest.model.takeUnless { it in ids }.orEmpty(),
        )
    } ?: return null
    val (before, after) = snapshots
    if (!before.sameModelTarget(provider) || !after.sameModelTarget(provider)) return null
    val beforeSelected = before.models.count { it.modelId in ids }
    val afterSelected = after.models.count { it.modelId in ids }
    return (beforeSelected - afterSelected).takeIf { it >= 0 }
}

internal enum class AiModelSaveResult { Saved, Duplicate, Missing }

/** Use the dialog's original row to preserve fields refreshed while it was open. */
internal fun saveAiModel(
    provider: AiConfig,
    original: AiModel?,
    saved: AiModel,
    mutate: AiProviderSnapshotMutation = AiProviders::mutateWithSnapshots,
): AiModelSaveResult {
    val originalId = original?.modelId
    fun applyChanges(latest: AiModel): AiModel {
        if (original == null) return saved
        return saved.copy(
            displayName = when {
                saved.displayName != original.displayName -> saved.displayName
                latest.displayName == original.modelId -> saved.modelId
                else -> latest.displayName
            },
            contextWindow = if (saved.contextWindow == original.contextWindow) latest.contextWindow else saved.contextWindow,
            reasoning = if (saved.reasoning == original.reasoning) latest.reasoning else saved.reasoning,
        )
    }

    fun conflict(current: AiConfig?): AiModelSaveResult? = when {
        current == null || !current.sameModelTarget(provider) -> AiModelSaveResult.Missing
        originalId != null && current.models.none { it.modelId == originalId } -> AiModelSaveResult.Missing
        saved.modelId != originalId && current.models.any { it.modelId == saved.modelId } -> AiModelSaveResult.Duplicate
        else -> null
    }

    val snapshots = mutate(provider.id) { latest ->
        // Recheck the original row and target inside the write lock.
        when {
            conflict(latest) != null -> latest
            originalId == null -> latest.copy(models = latest.models + saved)
            else -> latest.copy(
                models = latest.models.map { if (it.modelId == originalId) applyChanges(it) else it },
                model = if (latest.model == originalId) saved.modelId else latest.model,
            )
        }
    } ?: return AiModelSaveResult.Missing
    val (before, after) = snapshots
    conflict(before)?.let { return it }
    if (!after.sameModelTarget(provider)) return AiModelSaveResult.Missing
    val expectedModels = when {
        originalId == null -> before.models + saved
        else -> before.models.map { if (it.modelId == originalId) applyChanges(it) else it }
    }
    val expectedModel = if (before.model == originalId) saved.modelId else before.model
    return when {
        after.models == expectedModels && after.model == expectedModel -> AiModelSaveResult.Saved
        else -> conflict(after) ?: AiModelSaveResult.Missing
    }
}

/** A null count means the target changed or disappeared while the request was running. */
internal fun saveFetchedAiModels(
    request: AiConfig,
    remote: List<AiModel>,
    mutate: AiProviderSnapshotMutation = AiProviders::mutateWithSnapshots,
): Int? {
    fun availableFor(latest: AiConfig): List<AiModel> {
        val requestedIds = request.models.mapTo(mutableSetOf()) { it.modelId }
        val currentIds = latest.models.mapTo(mutableSetOf()) { it.modelId }
        return remote.filterNot { it.modelId in requestedIds && it.modelId !in currentIds }
    }
    val snapshots = mutate(request.id) { latest ->
        // A restore may have published a replacement since the fetch started.
        when {
            !latest.sameModelTarget(request) -> latest
            else -> latest.copy(models = mergeAiModels(latest.models, availableFor(latest)).first)
        }
    } ?: return null
    val (before, after) = snapshots
    if (!before.sameModelTarget(request) || !after.sameModelTarget(request)) return null
    val expected = mergeAiModels(before.models, availableFor(before)).first
    if (after.models != expected) return null
    val beforeIds = before.models.mapTo(mutableSetOf()) { it.modelId }
    val remoteIds = remote.mapTo(mutableSetOf()) { it.modelId }
    return expected.count { it.modelId in remoteIds && it.modelId !in beforeIds }
}

/** Test results for a new or edited connection belong to the unsaved draft until Save. */
internal fun AiProviderDraft.applyTestModels(
    request: AiConfig,
    original: AiConfig?,
    remote: List<AiModel>,
    updateDraft: (AiProviderDraft) -> Unit,
    isCurrentSession: () -> Boolean = { true },
    read: (String) -> AiConfig? = ::currentAiProvider,
    save: (AiConfig, List<AiModel>) -> Int? = { config, models -> saveFetchedAiModels(config, models) },
): Int? {
    if (!isCurrentSession() || !matches(request)) return null
    if (original != null) {
        val latest = read(original.id) ?: return null
        if (latest.sameModelTarget(request)) return save(request, remote)
        // An in-flight request for an obsolete saved target must not be put back in draft state.
        if (!latest.sameModelTarget(original)) return null
    }
    val (pending, added) = mergeAiModels(pendingModels, remote)
    updateDraft(copy(pendingModels = pending))
    return added
}
