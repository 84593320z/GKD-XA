package li.gkd.app.feature.settings.ai

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import li.gkd.app.MainViewModel
import li.gkd.app.R
import li.gkd.app.data.settings.AiConfig
import li.gkd.app.data.settings.AiEndpointMode
import li.gkd.app.store.AppStore.storeFlow
import li.gkd.app.text.UiStrings
import li.gkd.app.ui.component.GkIcon
import li.gkd.app.ui.component.GkIconButton
import li.gkd.app.ui.component.GkIcons
import li.gkd.app.ui.component.GkPageBottomSpace
import li.gkd.app.ui.component.GkPageScaffold
import li.gkd.app.ui.component.GkSizedIconButton
import li.gkd.app.ui.component.GkTextSwitch
import li.gkd.app.ui.component.LabeledField
import li.gkd.app.ui.component.PreferenceGroup
import li.gkd.app.ui.component.TextSearchListDialog
import li.gkd.app.ui.share.safeUiErrorLogSummary
import li.gkd.app.util.AiProtocolOption
import li.gkd.app.util.AiRuleGenerator
import li.gkd.app.util.LogUtils
import li.gkd.app.util.TimeUtils.throttle
import li.gkd.app.util.ToastUtils.toast
import li.gkd.app.util.findOption
import li.gkd.app.util.launchLogged
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.TabRow
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme

@Composable
fun AiProviderDetailPage(route: AiProviderDetailRoute) {
    val mainVm = MainViewModel.requireCurrent()
    val scope = rememberCoroutineScope()
    val store by storeFlow.collectAsStateWithLifecycle()
    val pageState = viewModel<AiProviderDetailViewModel>()

    val providerId = route.id
    val provider = providerId?.let { id -> store.aiProviders.firstOrNull { it.id == id } }

    if (providerId != null && provider == null) {
        MissingProviderPage(onBack = { mainVm.popPage() })
        return
    }

    val isNew = provider == null
    var tab by pageState.selectedTab
    val draftState = pageState.draftState(route) {
        provider?.let(AiProviderDraft::of) ?: AiProviderDraft.new(route.protocol)
    }
    val originalProvider = pageState.originalProvider(route) { provider }
    DisposableEffect(route, pageState) {
        onDispose {
            // Keep the draft when covered or rotating. A pop or a successful create retires it.
            if (route !in mainVm.backStack) {
                pageState.invalidateRequests(route)
                pageState.discardNewDraft(route)
            }
        }
    }
    val draft by draftState

    GkPageScaffold(
        title = when {
            isNew -> stringResource(R.string.ai_provider_new)
            draft.name.isBlank() -> stringResource(R.string.ai_provider_name)
            else -> draft.name
        },
        navigationIcon = {
            GkIconButton(
                imageVector = GkIcons.ArrowBack,
                contentDescription = stringResource(R.string.action_back),
                onClick = { mainVm.popPage() },
            )
        },
    ) { contentPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding)
                .consumeWindowInsets(contentPadding)
                .imePadding(),
        ) {
            if (!isNew) {
                TabRow(
                    tabs = listOf(stringResource(R.string.ai_provider_tab_config), stringResource(R.string.ai_provider_tab_models)),
                    selectedTabIndex = tab,
                    onTabSelected = { tab = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            Box(modifier = Modifier.weight(1f)) {
                if (isNew || tab == 0) {
                    AiProviderConfigTab(
                        provider = provider ?: AiConfig(),
                        draftState = draftState,
                        pageState = pageState,
                        originalProvider = originalProvider,
                        isNew = isNew,
                        scope = scope,
                        route = route,
                        onRemoved = { mainVm.popPage() },
                    )
                } else {
                    AiProviderModelsTab(provider)
                }
            }
        }
    }
}

@Composable
private fun MissingProviderPage(onBack: () -> Unit) {
    GkPageScaffold(
        title = stringResource(R.string.ai_provider_title),
        navigationIcon = {
            GkIconButton(
                imageVector = GkIcons.ArrowBack,
                contentDescription = stringResource(R.string.action_back),
                onClick = throttle(fn = onBack),
            )
        },
    ) { contentPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = stringResource(R.string.ai_provider_removed),
                style = MiuixTheme.textStyles.body2,
                color = colorScheme.onSurfaceVariantSummary,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            Spacer(modifier = Modifier.height(12.dp))
            TextButton(text = stringResource(R.string.action_back), onClick = throttle(fn = onBack))
        }
    }
}

@Composable
private fun AiProviderConfigTab(
    provider: AiConfig,
    draftState: MutableState<AiProviderDraft>,
    pageState: AiProviderDetailViewModel,
    originalProvider: AiConfig?,
    isNew: Boolean,
    scope: CoroutineScope,
    route: AiProviderDetailRoute,
    onRemoved: () -> Unit,
) {
    val mainVm = MainViewModel.requireCurrent()
    // The page-scoped request can outlive this tab. Read the ViewModel's current draft on return.
    var draft by draftState
    var apiKeyVisible by remember { mutableStateOf(false) }
    var headersExpanded by remember { mutableStateOf(false) }
    var showEndpointDlg by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<AiProviderFeedback?>(null) }
    var status by remember { mutableStateOf<AiProviderFeedback?>(null) }

    val protocolOption = AiProtocolOption.objects.findOption(draft.protocol)
    // 预览实际会请求的模型列表地址（地址补全/Azure 路径都在 AiRuleGenerator 里算）
    val baseUrl = draft.apiUrl.ifBlank { protocolOption.placeholder }
    val modelsEndpoint = if (draft.apiUrl.isBlank()) {
        "$baseUrl/models"
    } else {
        AiRuleGenerator.resolveModelsEndpoint(draft.apiUrl, draft.protocol)
    }

    fun update(transform: (AiProviderDraft) -> AiProviderDraft) {
        val next = draft.edit(transform)
        if (!next.sameTarget(draft)) pageState.invalidateRequests(route)
        draft = next
        // 任何一次改动都让上一次测试结果失效
        testResult = null
    }

    if (showEndpointDlg) {
        TextSearchListDialog(
            onDismiss = { showEndpointDlg = false },
            title = stringResource(R.string.ai_provider_endpoint_mode),
            selectedText = AiEndpointMode.labels[draft.endpointMode],
            textList = listOf(AiEndpointMode.CHAT, AiEndpointMode.RESPONSES).map { mode ->
                AiEndpointMode.labels[mode]!! to { update { it.copy(endpointMode = mode) } }
            },
        )
    }

    LazyColumn(modifier = Modifier.fillMaxSize()) {
        item(key = "connection") {
            AiSection(title = stringResource(R.string.ai_provider_connection_config)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    FieldLabel(stringResource(R.string.ai_provider_name_label))
                    TextField(
                        value = draft.name,
                        onValueChange = { v -> update { it.copy(name = v) } },
                        modifier = Modifier.fillMaxWidth(),
                        label = stringResource(R.string.ai_provider_example_name),
                        useLabelAsPlaceholder = true,
                        singleLine = true,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    FieldLabel("Base URL")
                    TextField(
                        value = draft.apiUrl,
                        onValueChange = { v -> update { it.copy(apiUrl = v) } },
                        modifier = Modifier.fillMaxWidth(),
                        label = protocolOption.placeholder,
                        useLabelAsPlaceholder = true,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    FieldLabel("API Key")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextField(
                            value = draft.apiKey,
                            onValueChange = { v -> update { it.copy(apiKey = v) } },
                            modifier = Modifier.weight(1f),
                            label = stringResource(R.string.ai_provider_api_key_prompt),
                            useLabelAsPlaceholder = true,
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            visualTransformation = if (apiKeyVisible) {
                                VisualTransformation.None
                            } else {
                                PasswordVisualTransformation()
                            },
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        GkSizedIconButton(
                            size = 48.dp,
                            iconSize = 24.dp,
                            onClickLabel = if (apiKeyVisible) stringResource(R.string.ai_provider_hide_api_key) else stringResource(R.string.ai_provider_show_api_key),
                            onClick = { apiKeyVisible = !apiKeyVisible },
                            imageVector = if (apiKeyVisible) GkIcons.VisibilityOff else GkIcons.Visibility,
                            contentDescription = stringResource(R.string.ai_provider_toggle_api_key),
                        )
                    }
                    if (draft.isAnthropic) {
                        Spacer(modifier = Modifier.height(12.dp))
                        FieldLabel("anthropic-version")
                        TextField(
                            value = draft.anthropicVersion,
                            onValueChange = { v -> update { it.copy(anthropicVersion = v) } },
                            modifier = Modifier.fillMaxWidth(),
                            label = AiConfig.DEFAULT_ANTHROPIC_VERSION,
                            useLabelAsPlaceholder = true,
                            singleLine = true,
                        )
                    }
                }
                if (!draft.isAnthropic) {
                    AiRowDivider(hasLeading = false)
                    AiPickerRow(
                        title = stringResource(R.string.ai_provider_endpoint_mode),
                        value = AiEndpointMode.labels[draft.endpointMode] ?: draft.endpointMode,
                        summary = if (draft.endpointMode == AiEndpointMode.RESPONSES) {
                            stringResource(R.string.ai_provider_responses_summary)
                        } else {
                            stringResource(R.string.ai_provider_chat_summary)
                        },
                        onClick = { showEndpointDlg = true },
                    )
                }
                AiRowDivider(hasLeading = false)
                BasicComponent(
                    title = if (testing) stringResource(R.string.ai_provider_test_loading) else stringResource(R.string.ai_provider_test_connection),
                    summary = stringResource(R.string.ai_provider_test_connection_summary, modelsEndpoint),
                    enabled = !testing,
                    onClick = throttle {
                        val error = draft.validationError()
                        if (error != null) {
                            testResult = AiProviderFeedback(UiStrings.ai_provider_api_error(UiStrings.ai_provider_validation_label, error), isError = true)
                            return@throttle
                        }
                        testing = true
                        testResult = null
                        val config = draft.toProvider(provider)
                        val requestToken = pageState.requestToken(route)
                        fun isCurrentRequest() = route in mainVm.backStack &&
                            pageState.isCurrentRequest(route, requestToken)
                        scope.launchLogged {
                            try {
                                AiRuleGenerator.fetchModels(config)
                                    .onSuccess { remote ->
                                        val added = draft.applyTestModels(
                                            request = config,
                                            original = provider.takeUnless { isNew },
                                            remote = remote,
                                            updateDraft = { draft = it },
                                            isCurrentSession = ::isCurrentRequest,
                                        )
                                        if (!isCurrentRequest() || !draft.matches(config)) return@onSuccess
                                        testResult = if (added == null) {
                                            AiProviderFeedback(UiStrings.ai_provider_save_error, isError = true)
                                        } else if (remote.isEmpty()) {
                                            AiProviderFeedback(UiStrings.ai_provider_models_empty_response)
                                        } else {
                                            AiProviderFeedback(UiStrings.ai_provider_test_success(remote.size, added))
                                        }
                                    }.onFailure { e ->
                                        if (e is CancellationException) throw e
                                        if (!isCurrentRequest() || !draft.matches(config)) return@onFailure
                                        LogUtils.d("AI provider connection test failed", safeUiErrorLogSummary(e))
                                        testResult = aiProviderFailureFeedback(UiStrings.ai_provider_connection_failed, e)
                                    }
                            } finally {
                                testing = false
                            }
                        }
                    },
                )
                testResult?.let { result ->
                    AiHint(
                        text = result.text,
                        error = result.isError,
                    )
                }
            }
        }

        item(key = "headers") {
            AiSection(title = stringResource(R.string.ai_provider_headers)) {
                val rotation by animateFloatAsState(if (headersExpanded) 180f else 0f)
                BasicComponent(
                    title = if (draft.headers.isEmpty()) stringResource(R.string.not_configured) else stringResource(R.string.ai_provider_headers_count, draft.headers.size),
                    summary = stringResource(R.string.ai_provider_headers_summary),
                    onClick = throttle { headersExpanded = !headersExpanded },
                    endActions = {
                        GkIcon(
                            imageVector = GkIcons.ExpandMore,
                            modifier = Modifier.rotate(rotation),
                            tint = colorScheme.onSurfaceVariantSummary,
                        )
                    },
                )
                if (headersExpanded) {
                    draft.headers.forEach { header ->
                        AiRowDivider(hasLeading = false)
                        HeaderRow(
                            header = header,
                            onNameChange = { name ->
                                update {
                                    it.copy(
                                        headers = it.headers.map { h ->
                                            if (h.key == header.key) h.copy(name = name) else h
                                        },
                                    )
                                }
                            },
                            onValueChange = { value ->
                                update {
                                    it.copy(
                                        headers = it.headers.map { h ->
                                            if (h.key == header.key) h.copy(value = value) else h
                                        },
                                    )
                                }
                            },
                            onRemove = {
                                update { it.copy(headers = it.headers.filterNot { h -> h.key == header.key }) }
                            },
                        )
                    }
                    AiRowDivider(hasLeading = false)
                    BasicComponent(
                        title = stringResource(R.string.ai_provider_headers_add),
                        endActions = { GkIcon(imageVector = GkIcons.Add) },
                        onClick = throttle { update { it.copy(headers = it.headers + AiHeaderDraft()) } },
                    )
                }
            }
        }

        item(key = "preferences") {
            AiSection(title = stringResource(R.string.ai_provider_preferences)) {
                GkTextSwitch(
                    title = stringResource(R.string.ai_provider_enable),
                    subtitle = stringResource(R.string.ai_provider_enable_summary),
                    checked = draft.enabled,
                    onCheckedChange = { v -> update { it.copy(enabled = v) } },
                )
                AiRowDivider(hasLeading = false)
                Column(modifier = Modifier.padding(16.dp)) {
                    FieldLabel(stringResource(R.string.ai_provider_system_prompt))
                    TextField(
                        value = draft.systemPrompt,
                        onValueChange = { v -> update { it.copy(systemPrompt = v) } },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
                        minLines = 3,
                        maxLines = 6,
                        label = stringResource(R.string.ai_provider_system_prompt_label),
                        useLabelAsPlaceholder = true,
                    )
                    AiHint(
                        text = stringResource(R.string.ai_provider_system_prompt_hint),
                        contentPadding = PaddingValues(top = 8.dp),
                    )
                }
            }
        }

        item(key = "params") {
            AiSection(title = stringResource(R.string.ai_provider_generation_parameters)) {
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    LabeledField(
                        label = "Temperature",
                        value = draft.temperature,
                        onValueChange = { v -> update { it.copy(temperature = v) } },
                        placeholder = stringResource(R.string.ai_provider_temperature_hint),
                        keyboardType = KeyboardType.Decimal,
                    )
                    LabeledField(
                        label = "Top P",
                        value = draft.topP,
                        onValueChange = { v -> update { it.copy(topP = v) } },
                        placeholder = stringResource(R.string.ai_provider_top_p_hint),
                        keyboardType = KeyboardType.Decimal,
                    )
                    LabeledField(
                        label = "Max Tokens",
                        value = draft.maxTokens,
                        onValueChange = { v -> update { it.copy(maxTokens = v) } },
                        placeholder = stringResource(R.string.ai_provider_max_tokens_hint, AiProviderDraft.MAX_TOKENS_LIMIT),
                        keyboardType = KeyboardType.Number,
                    )
                    AiHint(
                        text = stringResource(R.string.ai_provider_generation_hint),
                        contentPadding = PaddingValues(vertical = 8.dp),
                    )
                }
            }
        }

        item(key = "actions") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(top = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                TextButton(
                    text = when {
                        testing -> stringResource(R.string.ai_provider_processing)
                        isNew -> stringResource(R.string.ai_provider_create)
                        else -> stringResource(R.string.ai_provider_save_config)
                    },
                    enabled = !testing,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    onClick = throttle {
                        val error = draft.validationError()
                        if (error != null) {
                            status = AiProviderFeedback(UiStrings.ai_provider_api_error(UiStrings.ai_provider_save_error, error), isError = true)
                            return@throttle
                        }
                        // A replaced entry may still be visible during its exit transition.
                        if (mainVm.topRoute != route) return@throttle
                        pageState.invalidateRequests(route)
                        val saved = route.saveDraft(
                            draft,
                            expectedProvider = originalProvider,
                            replaceRoute = { mainVm.navigatePage(it, replaced = true) },
                        )
                        if (saved == null) {
                            status = AiProviderFeedback(UiStrings.ai_provider_save_error, isError = true)
                            return@throttle
                        }
                        if (isNew) {
                            toast(UiStrings.ai_provider_created(draft.name.trim()))
                        } else {
                            pageState.updateOriginalProvider(route, checkNotNull(saved))
                            // Once saved, future model edits (including deletions) belong to the model tab.
                            draft = draft.copy(pendingModels = emptyList())
                            val message = if (draft.enabled) {
                                UiStrings.ai_provider_saved
                            } else {
                                UiStrings.ai_provider_saved_disabled
                            }
                            status = AiProviderFeedback(message)
                            toast(UiStrings.ai_provider_config_saved)
                        }
                    },
                )
                status?.let { result ->
                    Text(
                        text = result.text,
                        style = MiuixTheme.textStyles.footnote2,
                        color = if (result.isError) {
                            colorScheme.error
                        } else {
                            colorScheme.primary
                        },
                        modifier = Modifier.padding(top = 8.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        }

        if (!isNew) {
            item(key = "danger") {
                PreferenceGroup {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !testing) {
                                scope.launch {
                                    val name = provider.name.ifBlank { UiStrings.ai_provider_unnamed }
                                    if (!mainVm.dialogRequests.confirm(
                                            title = UiStrings.ai_provider_remove,
                                            text = UiStrings.ai_provider_remove_confirmation(name),
                                            confirmText = UiStrings.ai_provider_remove_action,
                                            error = true,
                                        )
                                    ) return@launch
                                    if (!AiProviders.remove(checkNotNull(originalProvider))) {
                                        status = AiProviderFeedback(UiStrings.ai_provider_save_error, isError = true)
                                        return@launch
                                    }
                                    toast(UiStrings.ai_provider_remove_success(name))
                                    onRemoved()
                                }
                            }
                            .heightIn(min = 48.dp)
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.ai_provider_remove),
                            style = MiuixTheme.textStyles.subtitle,
                            color = colorScheme.error,
                        )
                    }
                }
            }
        }

        item(key = "bottom") {
            GkPageBottomSpace(height = 40.dp)
        }
    }
}

@Composable
private fun HeaderRow(
    header: AiHeaderDraft,
    onNameChange: (String) -> Unit,
    onValueChange: (String) -> Unit,
    onRemove: () -> Unit,
) {
    var visible by remember(header.key) { mutableStateOf(false) }
    Column(
        modifier = Modifier.fillMaxWidth().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            FieldLabel(stringResource(R.string.ai_provider_header_name))
            TextField(
                value = header.name,
                onValueChange = onNameChange,
                modifier = Modifier.fillMaxWidth(),
                label = stringResource(R.string.ai_provider_header_name_hint),
                useLabelAsPlaceholder = true,
                singleLine = true,
            )
            FieldLabel(stringResource(R.string.ai_provider_header_value))
            TextField(
                value = header.value,
                onValueChange = onValueChange,
                modifier = Modifier.fillMaxWidth(),
                label = stringResource(R.string.ai_provider_header_value_label),
                useLabelAsPlaceholder = true,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = if (visible) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            GkSizedIconButton(
                size = 48.dp,
                iconSize = 24.dp,
                onClickLabel = stringResource(R.string.ai_provider_header_value_toggle_action),
                onClick = { visible = !visible },
                imageVector = if (visible) GkIcons.VisibilityOff else GkIcons.Visibility,
                contentDescription = stringResource(R.string.ai_provider_header_value_toggle),
            )
            GkSizedIconButton(
                size = 48.dp,
                iconSize = 24.dp,
                onClickLabel = stringResource(R.string.ai_provider_header_remove),
                onClick = throttle(fn = onRemove),
                imageVector = GkIcons.Delete,
                contentDescription = stringResource(R.string.action_delete),
                tint = colorScheme.error,
            )
        }
    }
}

/** 卡片内的字段小标题，和 [LabeledField] 的排版保持一致。 */
@Composable
fun FieldLabel(text: String) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.footnote1,
        color = colorScheme.onSurfaceVariantSummary,
        modifier = Modifier.padding(bottom = 4.dp),
    )
}
