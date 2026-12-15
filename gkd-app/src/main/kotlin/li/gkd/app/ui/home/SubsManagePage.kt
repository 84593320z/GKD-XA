package li.gkd.app.ui.home

import li.gkd.app.ui.component.GkActionButton
import li.gkd.app.ui.component.GkIconButtonDefaults
import li.gkd.app.ui.component.GkPullToRefresh
import li.gkd.app.ui.component.GkRotatingLoadingIcon
import li.gkd.app.ui.component.GkTooltipIconButtonBox
import li.gkd.app.ui.component.gkPageBottomSpace
import li.gkd.app.MainViewModel
import li.gkd.app.R
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.rememberPullToRefreshState
import top.yukonga.miuix.kmp.theme.LocalContentColor
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import li.gkd.app.text.UiStrings
import li.gkd.app.core.state.Loadable
import li.gkd.app.data.subscription.SubscriptionResult
import li.gkd.app.feature.subscription.UpsertRuleGroupRoute
import li.gkd.app.store.AppStore.storeFlow
import li.gkd.app.ui.WebViewRoute
import li.gkd.app.ui.share.launchUi
import li.gkd.app.ui.share.message
import li.gkd.app.ui.share.safeUiErrorMessage
import li.gkd.app.util.ShortUrlSet
import li.gkd.app.util.ToastUtils.toast
import li.gkd.app.util.UpdateTimeOption
import li.gkd.app.util.findOption
import li.gkd.app.util.TimeUtils.throttle
import li.gkd.db.LOCAL_SUBS_ID
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import li.gkd.app.ui.component.GkAlertDialog
import li.gkd.app.ui.component.GkAnimatedFloatingActionButton
import li.gkd.app.ui.component.GkIconButton
import li.gkd.app.ui.component.GkIcons
import li.gkd.app.ui.component.GkSettingsDialog
import li.gkd.app.ui.component.SubsItemCard
import li.gkd.app.ui.component.PerfTopAppBar
import li.gkd.app.ui.component.PerfIconButton
import li.gkd.app.ui.component.PerfIcon
import li.gkd.app.ui.component.PerfDropdownMenu
import li.gkd.app.ui.component.PerfDropdownMenuItem
import li.gkd.app.ui.component.TextMenu
import li.gkd.app.ui.component.TextSwitch
import li.gkd.app.ui.component.rememberMultiSelectionState
import li.gkd.app.ui.component.rememberPinnedListScrollState
import li.gkd.app.ui.component.rememberReorderSession

@Composable
fun useSubsManagePage(): ScaffoldExt {
    val vm = viewModel<SubsManageVm>()
    val loadableState by vm.uiState.collectAsStateWithLifecycle()
    val state = loadableState.value
    return if (state == null) {
        subsManageStatePage(loadableState)
    } else {
        useLoadedSubsManagePage(vm, state)
    }
}

private fun subsManageStatePage(
    state: Loadable<SubsManageUiState>,
) = ScaffoldExt(
    navItem = BottomNavItem.SubsManage,
    content = { contentPadding ->
        val error = (state as? Loadable.Failure)?.cause
        Box(
            modifier = Modifier
                .padding(contentPadding)
                .fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = error?.let { safeUiErrorMessage(it, UiStrings.subscription_load_failed) }
                    ?: UiStrings.loading_progress,
                color = if (error == null) {
                    LocalContentColor.current
                } else {
                    MiuixTheme.colorScheme.error
                },
            )
        }
    },
)

@Composable
private fun useLoadedSubsManagePage(
    vm: SubsManageVm,
    state: SubsManageUiState,
): ScaffoldExt {
    val mainVm = MainViewModel.requireCurrent()
    val settingsDialogVisible by vm.settingsDialogVisibleFlow.collectAsStateWithLifecycle()
    val powerWarningItem by vm.powerWarningItemFlow.collectAsStateWithLifecycle()
    val store by storeFlow.collectAsStateWithLifecycle()
    val subItems = state.subItems
    val subsIdToRaw = state.subscriptions
    val scope = vm.scope
    val batchBusy by vm.batchBusyFlow.collectAsStateWithLifecycle()

    val refreshing = state.refreshing
    val pullToRefreshState = rememberPullToRefreshState()
    // 多选仅属于当前订阅 Tab 的临时交互状态，切换 Tab 后按设计清空，不要改为可保存状态。
    val selectionState = rememberMultiSelectionState<Long>()
    val tab by mainVm.tabFlow.collectAsStateWithLifecycle()
    val isSubsTab = tab == BottomNavItem.SubsManage.key
    val allIds = remember(subItems) { subItems.mapTo(mutableSetOf()) { it.id } }
    val selectedIds = if (isSubsTab) selectionState.selectedKeys intersect allIds else emptySet()
    val isSelectedMode = isSubsTab && selectionState.active
    val reorderSession = rememberReorderSession(subItems) { it.id }
    val orderSubItems = reorderSession.items
    BackHandler(enabled = isSelectedMode) {
        selectionState.clear()
    }
    LaunchedEffect(isSubsTab, allIds) {
        if (isSubsTab) {
            selectionState.retain(allIds)
        } else {
            selectionState.clear()
        }
    }

    if (settingsDialogVisible) {
        GkSettingsDialog(
            onDismissRequest = { vm.setSettingsDialogVisible(false) },
            title = UiStrings.subscription_settings,
        ) {
            TextMenu(
                title = UiStrings.subscriptions_update,
                option = UpdateTimeOption.objects.findOption(store.updateSubsInterval),
                onOptionChange = { vm.setUpdateInterval(it.value) },
            )
            TextSwitch(
                title = UiStrings.subscription_battery_warning,
                subtitle = UiStrings.subscription_battery_warning_setting,
                checked = store.subsPowerWarn,
                onCheckedChange = throttle(fn = vm::setPowerWarningEnabled),
            )
        }
    }

    powerWarningItem?.let { item ->
        GkAlertDialog(
            title = { Text(text = UiStrings.subscription_battery_warning) },
            text = {
                Column {
                    Text(text = UiStrings.subscription_multiple_enabled_warning)
                    Text(
                        text = UiStrings.subscription_battery_help,
                        modifier = Modifier.clickable(onClick = throttle {
                            vm.dismissPowerWarning()
                            mainVm.navigatePage(WebViewRoute(initUrl = ShortUrlSet.URL6))
                        }),
                        textDecoration = TextDecoration.Underline,
                        color = MiuixTheme.colorScheme.primary,
                    )
                }
            },
            properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
            onDismissRequest = {},
            confirmButton = {
                GkActionButton(
                    onClick = throttle(vm::confirmPowerWarning),
                    contentColor = MiuixTheme.colorScheme.error,
                ) {
                    Text(text = UiStrings.enable_anyway)
                }
            },
            dismissButton = {
                GkActionButton(onClick = vm::dismissPowerWarning) {
                    Text(text = UiStrings.action_cancel)
                }
            },
        )
    }

    val pageScrollState = rememberPinnedListScrollState()
    val scrollBehavior = pageScrollState.scrollBehavior
    val lazyListState = pageScrollState.listState
    ResetPageScrollOnRequest(BottomNavItem.SubsManage, pageScrollState::resetScrollAndAwait)
    return ScaffoldExt(
        navItem = BottomNavItem.SubsManage,
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            PerfTopAppBar(
                titleText = if (isSelectedMode) {
                    if (selectedIds.isNotEmpty()) selectedIds.size.toString() else ""
                } else {
                    BottomNavItem.SubsManage.label
                },
                miuixScrollBehavior = scrollBehavior,
                navigationIcon = {
                    if (isSelectedMode) {
                        PerfIconButton(
                            imageVector = PerfIcon.Close,
                            contentDescription = stringResource(R.string.selection_cancel),
                            onClick = { selectionState.clear() },
                        )
                    }
                },
                actions = {
                    var expanded by remember { mutableStateOf(false) }
                    if (isSelectedMode) {
                        val canDeleteIds = selectedIds - LOCAL_SUBS_ID
                        if (canDeleteIds.isNotEmpty()) {
                            val text = UiStrings.subscriptions_delete_confirmation(canDeleteIds.size) +
                                if (LOCAL_SUBS_ID in selectedIds) UiStrings.subscriptions_local_excluded_suffix else ""
                            PerfIconButton(
                                imageVector = PerfIcon.Delete,
                                contentDescription = stringResource(R.string.home_more_delete_selected_subscriptions),
                                onClick = {
                                    scope.launchUi {
                                        vm.runBatchAction {
                                            if (!mainVm.dialogRequests.confirm(
                                                title = UiStrings.subscription_delete,
                                                text = text,
                                                error = true,
                                            )) return@runBatchAction
                                            val result = vm.deleteSubscriptions(canDeleteIds)
                                            if (result is SubscriptionResult.Success) {
                                                selectionState.removeDeleted(canDeleteIds)
                                                toast(if (result.count > 0) UiStrings.subscriptions_deleted_count(result.count) else UiStrings.selected_subscriptions_changed)
                                            } else {
                                                result.message?.let { toast(it) }
                                            }
                                        }
                                    }
                                },
                            )
                        }
                    } else {
                        val refreshLabel = stringResource(R.string.home_more_refresh_subscriptions)
                        val refreshDesc = if (refreshing) {
                            stringResource(R.string.home_more_refreshing_subscriptions)
                        } else {
                            refreshLabel
                        }
                        GkTooltipIconButtonBox(contentDescription = refreshDesc) {
                            top.yukonga.miuix.kmp.basic.IconButton(
                                minWidth = 48.dp,
                                minHeight = 48.dp,
                                enabled = !refreshing,
                                modifier = Modifier.semantics(mergeDescendants = true) {
                                    role = Role.Button
                                    if (refreshing) disabled()
                                    onClick(label = refreshLabel, action = null)
                                },
                                onClick = throttle {
                                    if (refreshing) {
                                        toast(UiStrings.subscription_refresh_wait)
                                    } else {
                                        vm.refresh()
                                    }
                                },
                            ) {
                                GkRotatingLoadingIcon(
                                    loading = refreshing,
                                    imageVector = PerfIcon.Autorenew,
                                    contentDescription = refreshDesc,
                                )
                            }
                        }
                        PerfIconButton(
                            imageVector = if (store.enableMatch) PerfIcon.ToggleOn else PerfIcon.ToggleOff,
                            tint = if (!store.enableMatch) MiuixTheme.colorScheme.primary else LocalContentColor.current,
                            contentDescription = stringResource(
                                if (store.enableMatch) R.string.home_more_matching_enabled else R.string.home_more_matching_disabled,
                            ),
                            onClickLabel = UiStrings.switch_toggle,
                            onClick = throttle(vm::toggleMatching),
                        )
                        PerfIconButton(
                            imageVector = PerfIcon.PageInfo,
                            contentDescription = UiStrings.subscription_settings,
                            onClickLabel = UiStrings.settings_dialog_open,
                            onClick = { vm.setSettingsDialogVisible(true) },
                        )
                    }
                    PerfDropdownMenu(
                        expanded = expanded,
                        onDismissRequest = { expanded = false },
                        anchor = {
                            PerfIconButton(
                                imageVector = PerfIcon.MoreVert,
                                contentDescription = UiStrings.more_actions,
                                onClick = {
                                    if (refreshing && !isSelectedMode) {
                                        toast(UiStrings.subscription_refresh_wait)
                                    } else {
                                        expanded = true
                                    }
                                },
                            )
                        },
                    ) {
                        if (isSelectedMode) {
                            PerfDropdownMenuItem(
                                text = UiStrings.selection_all,
                                onClick = {
                                    expanded = false
                                    selectionState.selectAll(allIds)
                                },
                            )
                            PerfDropdownMenuItem(
                                text = UiStrings.selection_invert,
                                onClick = {
                                    expanded = false
                                    selectionState.invert(allIds)
                                },
                            )
                        } else {
                            PerfDropdownMenuItem(
                                text = UiStrings.app_rule_add,
                                onClick = throttle {
                                    expanded = false
                                    mainVm.navigatePage(
                                        UpsertRuleGroupRoute(
                                            subsId = LOCAL_SUBS_ID,
                                            groupKey = null,
                                            appId = "",
                                            forward = true,
                                        )
                                    )
                                },
                            )
                            PerfDropdownMenuItem(
                                text = UiStrings.global_rule_add,
                                onClick = throttle {
                                    expanded = false
                                    mainVm.navigatePage(
                                        UpsertRuleGroupRoute(
                                            subsId = LOCAL_SUBS_ID,
                                            groupKey = null,
                                            appId = null,
                                            forward = true,
                                        )
                                    )
                                },
                            )
                        }
                    }
                },
            )
        },
        floatingActionButton = {
            GkAnimatedFloatingActionButton(
                contentDescription = UiStrings.subscription_add,
                onClickLabel = UiStrings.subscription_add_dialog_open,
                visible = !isSelectedMode,
                onClick = {
                    if (refreshing) {
                        toast(UiStrings.subscription_refresh_wait_compact)
                    } else {
                        scope.launchUi {
                            // 新增订阅的下载/解析/保存都在对话框里完成并显示阶段
                            mainVm.subsLinkDialog.request()
                        }
                    }
                },
                imageVector = GkIcons.Add,
            )
        },
    ) { contentPadding ->
        val layoutDirection = LocalLayoutDirection.current
        val listContentPadding = PaddingValues(bottom = contentPadding.calculateBottomPadding())
        val reorderableLazyColumnState =
            rememberReorderableLazyListState(
                lazyListState = lazyListState,
                scrollThresholdPadding = listContentPadding,
            ) { from, to ->
                reorderSession.move(from.index, to.index)
            }
        // 底栏留白放进滚动内容；暂停提示仍在列表外，避免改变拖拽与选择索引。
        Column(
            modifier = Modifier
                .padding(
                    start = contentPadding.calculateStartPadding(layoutDirection),
                    top = contentPadding.calculateTopPadding(),
                    end = contentPadding.calculateEndPadding(layoutDirection),
                )
                .fillMaxSize(),
        ) {
            state.localCreationError?.let { error ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(
                            if (error is SecurityException) R.string.subscription_local_creation_denied
                            else R.string.subscription_local_creation_failed,
                        ),
                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                        color = MiuixTheme.colorScheme.error,
                        style = MiuixTheme.textStyles.body2,
                    )
                    GkActionButton(onClick = throttle(vm::retryLocalSubscription), enabled = !refreshing) {
                        Text(stringResource(R.string.action_retry))
                    }
                }
            }
            AnimatedVisibility(
                visible = !store.enableMatch,
                enter = expandVertically(expandFrom = Alignment.Top),
                exit = shrinkVertically(shrinkTowards = Alignment.Top),
            ) {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .fillMaxWidth(),
                    colors = CardDefaults.defaultColors(color = MiuixTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MiuixTheme.colorScheme.onSurface,
                    ),
                ) {
                    Row(
                        modifier = Modifier
                            .heightIn(min = 56.dp)
                            .padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = buildAnnotatedString {
                                withStyle(SpanStyle(fontWeight = FontWeight.Medium)) {
                                    append(UiStrings.rule_matching_paused)
                                }
                                withStyle(SpanStyle(color = MiuixTheme.colorScheme.onSurfaceVariantSummary)) {
                                    append(UiStrings.rule_matching_resume_suffix)
                                }
                            },
                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                            style = MiuixTheme.textStyles.body2,
                        )
                        GkIconButton(
                            imageVector = GkIcons.FlashOn,
                            contentDescription = UiStrings.rule_matching_enable,
                            colors = GkIconButtonDefaults.iconButtonColors(
                                containerColor = MiuixTheme.colorScheme.primaryContainer,
                                contentColor = MiuixTheme.colorScheme.onPrimaryContainer,
                            ),
                            onClickLabel = UiStrings.rule_matching_enable,
                            onClick = vm::enableMatching,
                        )
                    }
                }
            }
            GkPullToRefresh(
                modifier = Modifier.weight(1f),
                state = pullToRefreshState,
                contentPadding = listContentPadding,
                isRefreshing = refreshing,
                onRefresh = vm::refresh,
            ) {
                LazyColumn(
                    state = lazyListState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = listContentPadding,
                ) {
                    itemsIndexed(orderSubItems, { _, subItem -> subItem.id }) { index, subItem ->
                        // Keep the initial gesture alive after it enters selection mode.
                        val canDrag = reorderSession.dragging ||
                            (isSubsTab && !refreshing && !batchBusy && !isSelectedMode && orderSubItems.size > 1)
                        ReorderableItem(
                            state = reorderableLazyColumnState,
                            key = subItem.id,
                            enabled = canDrag,
                        ) {
                            val interactionSource = remember { MutableInteractionSource() }
                            SubsItemCard(
                                modifier = Modifier.longPressDraggableHandle(
                                    enabled = canDrag,
                                    interactionSource = interactionSource,
                                    onDragStarted = {
                                        reorderSession.startDragging()
                                        if (isSubsTab && !isSelectedMode) {
                                            selectionState.select(subItem.id)
                                        }
                                    },
                                    onDragStopped = {
                                        val result = reorderSession.finishDragging()
                                        if (result.moved) {
                                            selectionState.clear()
                                        }
                                        result.reorderedItems?.let { reorderedItems ->
                                            val changedItems = reorderedItems.mapIndexedNotNull { index, item ->
                                                item.copy(order = index).takeIf { it.order != item.order }
                                            }
                                            if (changedItems.isNotEmpty()) {
                                                vm.updateOrder(changedItems)
                                            }
                                        }
                                    },
                                ),
                                interactionSource = interactionSource,
                                subsItem = subItem,
                                subscription = subsIdToRaw[subItem.id],
                                index = index + 1,
                                isSelectedMode = isSelectedMode,
                                isSelected = selectedIds.contains(subItem.id),
                                matchingEnabled = store.enableMatch,
                                selectionEnabled = isSubsTab && !batchBusy && !refreshing && !reorderSession.dragging,
                                handlesLongPress = !canDrag,
                                loadError = state.loadErrors[subItem.id],
                                refreshError = state.refreshErrors[subItem.id],
                                refreshing = refreshing,
                                onCheckedChange = { checked ->
                                    vm.requestSubscriptionEnabled(subItem, checked)
                                },
                                onSelect = {
                                    if (isSubsTab && !batchBusy && !refreshing && !reorderSession.dragging) {
                                        selectionState.select(subItem.id)
                                    }
                                },
                                onSelectedChange = {
                                    if (isSubsTab) selectionState.toggle(subItem.id)
                                },
                            )
                        }
                    }
                    gkPageBottomSpace()
                }
            }
        }
    }
}
