package li.gkd.app.feature.settings.ai

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import li.gkd.app.MainViewModel
import li.gkd.app.R
import li.gkd.app.data.settings.AiConfig
import li.gkd.app.data.settings.AiModel
import li.gkd.app.text.UiStrings
import li.gkd.app.ui.component.GkAlertDialog
import li.gkd.app.ui.component.GkCheckbox
import li.gkd.app.ui.component.GkIcons
import li.gkd.app.ui.component.GkPageBottomSpace
import li.gkd.app.ui.component.GkSizedIconButton
import li.gkd.app.ui.component.GkTextSwitch
import li.gkd.app.ui.component.PreferenceGroup
import li.gkd.app.ui.share.safeUiErrorLogSummary
import li.gkd.app.util.AiRuleGenerator
import li.gkd.app.util.LogUtils
import li.gkd.app.util.TimeUtils.throttle
import li.gkd.app.util.ToastUtils.toast
import li.gkd.app.util.launchLogged
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme

@Composable
fun AiProviderModelsTab(provider: AiConfig) {
    // A restore can reuse a provider ID for a different connection. Retire the old dialogs,
    // selections and fetch scope together, while ordinary model edits keep the tab state.
    val target = remember(
        provider.id, provider.protocol, provider.endpointMode, provider.apiUrl, provider.apiKey,
        provider.anthropicVersion, provider.headers,
    ) { Any() }
    key(target) { AiProviderModelsContent(provider) }
}

@Composable
private fun AiProviderModelsContent(provider: AiConfig) {
    val mainVm = MainViewModel.requireCurrent()
    val scope = rememberCoroutineScope()

    var fetching by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<AiProviderFeedback?>(null) }
    var query by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<AiModel?>(null) }
    var creating by remember { mutableStateOf(false) }
    var selectionMode by remember(provider.id) { mutableStateOf(false) }
    var selected by remember(provider.id) { mutableStateOf(setOf<String>()) }

    val keyword = query.trim()
    val filtered = remember(provider.models, keyword) {
        if (keyword.isEmpty()) {
            provider.models
        } else {
            provider.models.filter {
                it.displayName.contains(keyword, true) || it.modelId.contains(keyword, true)
            }
        }
    }

    // The displayed list is also the complete scope of every bulk action.
    val filteredIds = remember(filtered) { filtered.mapTo(mutableSetOf()) { it.modelId } }
    val selectedIds = selected.intersect(filteredIds)
    val allFilteredSelected = filteredIds.isNotEmpty() && selectedIds == filteredIds
    val listTitle = if (keyword.isEmpty()) {
        stringResource(R.string.ai_model_saved_count, provider.models.size)
    } else {
        stringResource(R.string.ai_model_matched_count, filtered.size, provider.models.size)
    }

    fun setModelId(modelId: String) {
        if (!selectAiModel(provider, modelId)) toast(UiStrings.ai_provider_save_error)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        LazyColumn(modifier = Modifier.weight(1f)) {
            item(key = "actions") {
                AiSection(title = stringResource(R.string.ai_model_manage)) {
                    BasicComponent(
                        title = if (fetching) stringResource(R.string.ai_model_fetching) else stringResource(R.string.ai_model_fetch),
                        summary = stringResource(
                            R.string.ai_model_fetch_summary,
                            if (provider.apiUrl.isBlank()) stringResource(R.string.ai_model_no_url)
                            else AiRuleGenerator.resolveModelsEndpoint(provider.apiUrl, provider.protocol),
                        ),
                        enabled = !fetching,
                        startAction = { AiRowIcon(imageVector = GkIcons.ArrowDownward) },
                        onClick = throttle {
                            val error = AiRuleGenerator.validateAiConfig(provider, requireModel = false)
                            if (error != null) {
                                toast(error)
                                return@throttle
                            }
                            fetching = true
                            message = null
                            scope.launchLogged {
                                try {
                                    AiRuleGenerator.fetchModels(provider)
                                        .onSuccess { remote ->
                                            if (saveFetchedAiModels(provider, remote) == null) {
                                                message = AiProviderFeedback(
                                                    UiStrings.ai_provider_save_error,
                                                    isError = true,
                                                )
                                                return@onSuccess
                                            }
                                            message = if (remote.isEmpty()) {
                                                AiProviderFeedback(UiStrings.ai_provider_models_empty_response)
                                            } else {
                                                AiProviderFeedback(UiStrings.ai_model_fetch_success(remote.size))
                                            }
                                        }.onFailure { e ->
                                            if (e is CancellationException) throw e
                                            LogUtils.d("AI provider model fetch failed", safeUiErrorLogSummary(e))
                                            message = aiProviderFailureFeedback(UiStrings.ai_provider_models_fetch_failed, e)
                                        }
                                } finally {
                                    fetching = false
                                }
                            }
                        },
                    )
                    AiRowDivider(hasLeading = false)
                    BasicComponent(
                        title = stringResource(R.string.ai_model_add_custom),
                        summary = stringResource(R.string.ai_model_add_custom_summary),
                        enabled = !fetching,
                        startAction = { AiRowIcon(imageVector = GkIcons.Add) },
                        onClick = throttle {
                            creating = true
                            editing = AiModel(modelId = "", displayName = "")
                        },
                    )
                    AiRowDivider(hasLeading = false)
                    BasicComponent(
                        title = if (selectionMode) stringResource(R.string.ai_model_exit_multiselect) else stringResource(R.string.ai_model_bulk_manage),
                        summary = stringResource(R.string.ai_model_bulk_summary),
                        enabled = !fetching,
                        startAction = { AiRowIcon(imageVector = GkIcons.Check) },
                        onClick = throttle {
                            selectionMode = !selectionMode
                            selected = emptySet()
                        },
                    )
                    message?.let { result ->
                        AiRowDivider(hasLeading = false)
                        AiHint(
                            text = result.text,
                            error = result.isError,
                        )
                    }
                }
            }

            item(key = "search") {
                TextField(
                    value = query,
                    onValueChange = {
                        if (query != it) selected = emptySet()
                        query = it
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    label = stringResource(R.string.ai_model_search),
                    useLabelAsPlaceholder = true,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                )
            }

            if (filtered.isEmpty()) {
                item(key = "models_empty") {
                    AiSection(title = listTitle) {
                        AiHint(
                            text = if (provider.models.isEmpty()) {
                                stringResource(R.string.ai_model_none)
                            } else {
                                stringResource(R.string.ai_model_no_matches)
                            },
                            modifier = Modifier.padding(vertical = 20.dp),
                        )
                    }
                }
            } else {
                item(key = "models_title") {
                    SmallTitle(
                        text = listTitle,
                        modifier = Modifier.semantics { heading() },
                        insideMargin = PaddingValues(start = 32.dp, end = 32.dp, top = 12.dp, bottom = 8.dp),
                    )
                }
                items(filtered, key = { "model:${it.modelId}" }) { model ->
                    PreferenceGroup {
                        ModelRow(
                            provider = provider,
                            model = model,
                            selectionMode = selectionMode,
                            checked = model.modelId in selectedIds,
                            onToggleChecked = {
                                selected = if (model.modelId in selectedIds) {
                                    selectedIds - model.modelId
                                } else {
                                    selectedIds + model.modelId
                                }
                            },
                            onEdit = {
                                creating = false
                                editing = model
                            },
                            onSetCurrent = { setModelId(model.modelId) },
                        )
                    }
                }
            }

            item(key = "bottom") {
                GkPageBottomSpace(height = 40.dp)
            }
        }

        if (selectionMode) {
            PreferenceGroup {
                Column {
                    Text(
                        text = stringResource(R.string.ai_model_selected_count, selectedIds.size, filtered.size),
                        style = MiuixTheme.textStyles.body2,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        GkSizedIconButton(
                            size = 48.dp,
                            iconSize = 24.dp,
                            onClickLabel = stringResource(R.string.ai_model_exit_multiselect),
                            onClick = throttle {
                                selectionMode = false
                                selected = emptySet()
                            },
                            imageVector = GkIcons.Close,
                            contentDescription = stringResource(R.string.ai_model_exit_multiselect),
                        )
                        TextButton(
                            text = when {
                                allFilteredSelected -> stringResource(R.string.ai_model_deselect_all)
                                keyword.isNotEmpty() -> stringResource(R.string.ai_model_select_matches)
                                else -> stringResource(R.string.ai_model_select_all)
                            },
                            enabled = filteredIds.isNotEmpty() && !fetching,
                            modifier = Modifier.weight(1f),
                            onClick = throttle {
                                selected = if (allFilteredSelected) emptySet() else filteredIds
                            },
                        )
                        TextButton(
                            text = stringResource(R.string.action_delete),
                            enabled = selectedIds.isNotEmpty() && !fetching,
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.textButtonColorsPrimary(
                                color = colorScheme.error,
                                textColor = colorScheme.onError,
                            ),
                            onClick = throttle {
                                // Confirm and delete the same visible selection, even if state changes.
                                val idsToDelete = selectedIds
                                scope.launch {
                                    if (!mainVm.dialogRequests.confirm(
                                            title = UiStrings.ai_model_delete,
                                            text = UiStrings.ai_model_delete_confirmation(idsToDelete.size),
                                            confirmText = UiStrings.action_delete,
                                            error = true,
                                        )
                                    ) return@launch
                                    val deleted = deleteAiModels(provider, idsToDelete)
                                    when {
                                        deleted == null || deleted == 0 -> message = AiProviderFeedback(
                                            UiStrings.ai_provider_save_error, isError = true,
                                        )
                                        else -> {
                                            toast(UiStrings.ai_model_deleted_count(deleted))
                                            selected = emptySet()
                                        }
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    editing?.let { model ->
        ModelEditDialog(
            model = model,
            isNew = creating,
            onDismiss = { editing = null },
            onSubmit = { saved ->
                when (saveAiModel(provider, model.takeUnless { creating }, saved)) {
                    AiModelSaveResult.Duplicate -> {
                        toast(UiStrings.ai_model_duplicate(saved.modelId))
                        return@ModelEditDialog
                    }
                    AiModelSaveResult.Missing -> {
                        editing = null
                        message = AiProviderFeedback(UiStrings.ai_provider_save_error, isError = true)
                        return@ModelEditDialog
                    }
                    AiModelSaveResult.Saved -> Unit
                }
                editing = null
                message = AiProviderFeedback(
                    if (creating) UiStrings.ai_model_added(saved.displayName)
                    else UiStrings.ai_model_updated(saved.displayName),
                )
            },
            onDelete = if (creating) null else {
                {
                    val deleted = deleteAiModels(provider, setOf(model.modelId))
                    editing = null
                    message = AiProviderFeedback(
                        if (deleted == 1) UiStrings.ai_model_deleted(model.displayName)
                        else if (deleted != null && deleted > 1) UiStrings.ai_model_deleted_count(deleted)
                        else UiStrings.ai_provider_save_error,
                        isError = deleted == null || deleted <= 0,
                    )
                }
            },
        )
    }
}

@Composable
internal fun ModelRow(
    provider: AiConfig,
    model: AiModel,
    selectionMode: Boolean,
    checked: Boolean,
    onToggleChecked: () -> Unit,
    onEdit: () -> Unit,
    onSetCurrent: () -> Unit,
) {
    val isCurrent = provider.model == model.modelId
    BasicComponent(
        modifier = Modifier.semantics {
            if (selectionMode) {
                toggleableState = if (checked) ToggleableState.On else ToggleableState.Off
            } else {
                selected = isCurrent
            }
        },
        role = if (selectionMode) Role.Checkbox else Role.RadioButton,
        onClick = if (selectionMode) onToggleChecked else onSetCurrent,
        onClickLabel = if (selectionMode) null else stringResource(R.string.ai_model_set_current),
        endActions = {
            if (selectionMode) {
                GkCheckbox(
                    checked = checked,
                    key = model.modelId,
                    modifier = Modifier.clearAndSetSemantics {},
                )
            } else {
                GkSizedIconButton(
                    size = 48.dp,
                    iconSize = 24.dp,
                    onClickLabel = stringResource(R.string.ai_model_edit_params),
                    onClick = throttle(fn = onEdit),
                    imageVector = GkIcons.Edit,
                    contentDescription = stringResource(R.string.action_edit),
                )
                Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                    AiRadioIndicator(selected = isCurrent)
                }
            }
        },
        bottomAction = {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AiTagChip(text = stringResource(R.string.ai_model_context, formatTokens(model.contextWindow)))
                if (model.reasoning == true) AiTagChip(text = stringResource(R.string.ai_model_reasoning))
                if (isCurrent) AiTagChip(text = stringResource(R.string.ai_model_current), emphasized = true)
            }
        },
    ) {
        Text(
            text = model.displayName.ifBlank { model.modelId },
            style = MiuixTheme.textStyles.headline1,
            color = colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = model.modelId,
            style = MiuixTheme.textStyles.body2,
            color = colorScheme.onSurfaceVariantSummary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

@Composable
private fun ModelEditDialog(
    model: AiModel,
    isNew: Boolean,
    onDismiss: () -> Unit,
    onSubmit: (AiModel) -> Unit,
    onDelete: (() -> Unit)?,
) {
    var displayName by remember(model.modelId, isNew) { mutableStateOf(model.displayName) }
    var modelId by remember(model.modelId, isNew) { mutableStateOf(model.modelId) }
    var contextWindow by remember(model.modelId, isNew) {
        mutableStateOf(model.contextWindow.takeIf { it > 0 }?.toString().orEmpty())
    }
    var reasoning by remember(model.modelId, isNew) { mutableStateOf(model.reasoning) }
    val contextError = contextWindow.takeIf { it.isNotBlank() && (it.trim().toIntOrNull() ?: -1) < 0 }
    val canSave = displayName.isNotBlank() && modelId.isNotBlank() && contextError == null

    GkAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = if (isNew) stringResource(R.string.ai_model_add) else stringResource(R.string.ai_model_edit)) },
        text = {
            Column {
                FieldLabel(stringResource(R.string.ai_model_display_name))
                TextField(
                    value = displayName,
                    onValueChange = { displayName = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = stringResource(R.string.ai_model_display_name),
                    useLabelAsPlaceholder = true,
                    singleLine = true,
                )
                Spacer(modifier = Modifier.height(12.dp))
                FieldLabel(stringResource(R.string.ai_model_id))
                TextField(
                    value = modelId,
                    onValueChange = { modelId = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = stringResource(R.string.ai_model_id),
                    useLabelAsPlaceholder = true,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                )
                Spacer(modifier = Modifier.height(12.dp))
                FieldLabel(stringResource(R.string.ai_model_context_length))
                TextField(
                    value = contextWindow,
                    onValueChange = { contextWindow = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = stringResource(R.string.ai_model_context_length),
                    useLabelAsPlaceholder = true,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                contextError?.let {
                    AiHint(text = stringResource(R.string.ai_model_context_invalid), error = true, contentPadding = PaddingValues(top = 8.dp))
                }
                Spacer(modifier = Modifier.height(8.dp))
                GkTextSwitch(
                    title = stringResource(R.string.ai_model_reasoning),
                    subtitle = stringResource(R.string.ai_model_reasoning_summary),
                    checked = reasoning == true,
                    onCheckedChange = { reasoning = it },
                )
                onDelete?.let { delete ->
                    TextButton(
                        text = stringResource(R.string.ai_model_delete_single),
                        onClick = throttle(fn = delete),
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.textButtonColors(
                            textColor = colorScheme.error,
                        ),
                    )
                }
            }
        },
        dismissButton = {
            TextButton(
                text = stringResource(R.string.action_cancel),
                onClick = throttle(fn = onDismiss),
            )
        },
        confirmButton = {
            TextButton(
                text = stringResource(R.string.action_save),
                enabled = canSave,
                onClick = throttle {
                    onSubmit(
                        AiModel(
                            modelId = modelId.trim(),
                            displayName = displayName.trim(),
                            contextWindow = contextWindow.trim().toIntOrNull() ?: 0,
                            reasoning = reasoning,
                        ),
                    )
                },
            )
        },
    )
}
