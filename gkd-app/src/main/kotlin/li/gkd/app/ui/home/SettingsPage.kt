package li.gkd.app.ui.home

import android.view.KeyEvent
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import top.yukonga.miuix.kmp.basic.Text
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import li.gkd.app.MainActivity
import li.gkd.app.MainViewModel
import li.gkd.app.R
import li.gkd.app.permission.PermissionStates
import li.gkd.app.priv.privilegeContextFlow
import li.gkd.app.service.StatusService
import li.gkd.app.service.TrackService
import li.gkd.app.service.fixRestartAutomatorService
import li.gkd.app.store.AppStore
import li.gkd.app.store.AppStore.storeFlow
import li.gkd.app.store.AppStore.actionCountFlow
import li.gkd.app.data.subscription.SubscriptionState
import li.gkd.app.notif.ActionTipNotif
import li.gkd.app.notif.replaceNotificationTemplate
import li.gkd.app.feature.settings.AboutRoute
import li.gkd.app.feature.settings.AdvancedPageRoute
import li.gkd.app.ui.BlockA11yAppListRoute
import li.gkd.app.ui.PrivilegeServiceRoute
import li.gkd.app.ui.component.GkFullscreenDialog
import li.gkd.app.ui.component.GkFormTextField
import li.gkd.app.ui.component.GkBottomActionBar
import li.gkd.app.ui.component.GkIcon
import li.gkd.app.ui.component.GkIcons
import li.gkd.app.ui.component.PerfAlertDialog
import li.gkd.app.ui.component.PerfIcon
import li.gkd.app.ui.component.PerfIconButton
import li.gkd.app.ui.component.PerfTopAppBar
import li.gkd.app.ui.component.PreferenceGroup
import li.gkd.app.ui.component.SettingItem
import li.gkd.app.ui.component.TextListDialog
import li.gkd.app.ui.component.TextMenu
import li.gkd.app.ui.component.TextSwitch
import li.gkd.app.ui.component.autoFocus
import li.gkd.app.ui.component.effect.isRuntimeShaderSupported
import li.gkd.app.ui.component.effect.rememberMiuixBlurEnabled
import li.gkd.app.ui.component.useScrollBehaviorState
import li.gkd.app.ui.share.launchUi
import li.gkd.app.ui.share.launchUiAction
import li.gkd.app.ui.share.statusText
import li.gkd.app.ui.style.EmptyHeight
import li.gkd.app.ui.style.GkProvideTextStyle
import li.gkd.app.ui.style.iconTextSize
import li.gkd.app.ui.style.itemHorizontalPadding
import li.gkd.app.ui.style.lineHeightDp
import li.gkd.app.text.UiStrings

import li.gkd.app.util.ActionTipStyleOption
import li.gkd.app.util.MiuixBlurModeOption

import li.gkd.app.util.ActionTipLiveDurationOption
import li.gkd.app.util.AndroidTarget
import li.gkd.app.util.DarkThemeOption
import li.gkd.app.util.findOption
import li.gkd.app.util.ActionToastTemplate
import li.gkd.app.util.ToastUtils.showActionTip
import li.gkd.app.util.FolderUtils
import li.gkd.app.util.IntentUtils.openAppDetailsSettings
import li.gkd.app.util.TimeUtils.throttle
import li.gkd.app.util.ToastUtils.toast
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.squircle.squircleClip
import top.yukonga.miuix.kmp.theme.LocalContentColor
import top.yukonga.miuix.kmp.theme.MiuixTheme

private const val ZIP_MIME_TYPE = "application/zip"



@Composable
fun useSettingsPage(): ScaffoldExt {
    val mainVm = MainViewModel.requireCurrent()
    val context = LocalActivity.current as MainActivity
    val store by storeFlow.collectAsStateWithLifecycle()
    val vm = viewModel<SettingsVm>()
    val scope = vm.scope
    val actionScope = vm.scope

    // ---------------- 触发提示文案 ----------------
    var showToastInputDlg by rememberSaveable { mutableStateOf(false) }
    if (showToastInputDlg) {
        var value by rememberSaveable { mutableStateOf(store.actionToast) }
        val maxCharLen = 64
        PerfAlertDialog(
            properties = DialogProperties(dismissOnClickOutside = false),
            title = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(text = stringResource(R.string.action_toast))
                    PerfIconButton(
                        imageVector = PerfIcon.HelpOutline,
                        contentDescription = stringResource(R.string.settings_template_rules),
                        onClickLabel = stringResource(R.string.settings_template_rules_open),
                        onClick = throttle {
                            scope.launchUi {
                                mainVm.dialogRequests.showMessage(
                                    title = UiStrings.settings_template_rules,
                                    text = UiStrings.action_toast_template_help,
                                )
                            }
                        },
                    )
                }
            },
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    GkFormTextField(
                        value = value,
                        onValueChange = {
                            value = it.take(maxCharLen)
                        },
                        label = stringResource(R.string.action_toast_body_label),
                        placeholder = stringResource(R.string.toast_text_input_hint),
                        modifier = Modifier
                            .fillMaxWidth()
                            .autoFocus(),
                    )
                    Text(
                        text = "${value.length} / $maxCharLen",
                        modifier = Modifier.fillMaxWidth(),
                        textAlign = TextAlign.End,
                    )
                }
            },
            onDismissRequest = { showToastInputDlg = false },
            confirmButton = {
                TextButton(
                    text = stringResource(R.string.action_confirm),
                    enabled = value.isNotEmpty(),
                    onClick = {
                        if (value != storeFlow.value.actionToast) {
                            AppStore.updateSettings { it.copy(actionToast = value) }
                            toast(UiStrings.update_success)
                        }
                        showToastInputDlg = false
                    },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                )
            },
            dismissButton = {
                TextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = { showToastInputDlg = false },
                    modifier = Modifier.weight(1f),
                )
            }
        )
    }

    // ---------------- 通知文案 ----------------
    var showNotifTextInputDlg by rememberSaveable { mutableStateOf(false) }
    if (showNotifTextInputDlg) {
        var titleValue by rememberSaveable { mutableStateOf(store.customNotifTitle) }
        var textValue by rememberSaveable { mutableStateOf(store.customNotifText) }
        PerfAlertDialog(
            properties = DialogProperties(dismissOnClickOutside = false),
            title = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(text = stringResource(R.string.notification_text))
                    PerfIconButton(
                        imageVector = PerfIcon.HelpOutline,
                        contentDescription = stringResource(R.string.settings_template_rules),
                        onClickLabel = stringResource(R.string.settings_template_rules_open),
                        onClick = throttle {
                            scope.launchUi {
                                mainVm.dialogRequests.showMessage(
                                    title = UiStrings.settings_template_rules,
                                    text = UiStrings.notification_template_help,
                                )
                            }
                        },
                    )
                }
            },
            text = {
                val titleMaxLen = 32
                val textMaxLen = 64
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    GkFormTextField(
                        value = titleValue,
                        onValueChange = {
                            titleValue = (if (it.length > titleMaxLen) it.take(titleMaxLen) else it)
                                .filter { c -> c !in "\n\r" }
                        },
                        label = stringResource(R.string.notification_title_label),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = "${titleValue.length} / $titleMaxLen",
                        modifier = Modifier.fillMaxWidth(),
                        textAlign = TextAlign.End,
                    )
                    GkFormTextField(
                        value = textValue,
                        onValueChange = {
                            textValue = if (it.length > textMaxLen) it.take(textMaxLen) else it
                        },
                        label = stringResource(R.string.notification_subtitle_label),
                        maxLines = 4,
                        modifier = Modifier
                            .fillMaxWidth()
                            .autoFocus(),
                    )
                    Text(
                        text = "${textValue.length} / $textMaxLen",
                        modifier = Modifier.fillMaxWidth(),
                        textAlign = TextAlign.End,
                    )
                }
            },
            onDismissRequest = { showNotifTextInputDlg = false },
            confirmButton = {
                TextButton(
                    text = stringResource(R.string.action_confirm),
                    onClick = {
                        // 只更新文案，不改变「通知文案」开关状态（与旧版一致）
                        if (vm.saveNotificationText(store.useCustomNotifText, titleValue, textValue)) {
                            toast(UiStrings.update_success)
                        }
                        showNotifTextInputDlg = false
                    },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                )
            },
            dismissButton = {
                TextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = { showNotifTextInputDlg = false },
                    modifier = Modifier.weight(1f),
                )
            })
    }

    // ---------------- 局部关闭引导 ----------------
    var showA11yBlockDlg by rememberSaveable { mutableStateOf(false) }
    if (showA11yBlockDlg) {
        BlockA11yDialog(onDismissRequest = { showA11yBlockDlg = false })
    }

    // ---------------- 备份恢复 ----------------
    var showBackupDlg by rememberSaveable { mutableStateOf(false) }
    var showExportBackupDlg by rememberSaveable { mutableStateOf(false) }
    if (showBackupDlg) {
        TextListDialog(
            onDismiss = { showBackupDlg = false },
            textList = listOf(
                stringResource(R.string.backup_import_label) to {
                    actionScope.launchUi {
                        val uri = mainVm.activityResults.openDocument(ZIP_MIME_TYPE)
                        if (uri == null) {
                            toast(UiStrings.file_not_selected)
                            return@launchUi
                        }
                        mainVm.importBackup(uri)
                    }
                },
                stringResource(R.string.backup_export) to {
                    showBackupDlg = false
                    showExportBackupDlg = true
                },
            )
        )
    }
    if (showExportBackupDlg) {
        TextListDialog(
            onDismiss = { showExportBackupDlg = false },
            textList = listOf(
                stringResource(R.string.backup_share_to_app) to {
                    actionScope.launchUi {
                        if (!mainVm.dialogRequests.confirm(
                                title = UiStrings.backup_share_full_confirm,
                                text = UiStrings.backup_full_credentials_warning,
                                confirmText = UiStrings.backup_share_continue,
                            )
                        ) return@launchUi
                        val file = vm.exportBackup()
                        MainActivity.awaitCurrentResumed().shareFile(file, UiStrings.backup_share)
                    }
                },
                stringResource(R.string.action_save_to_downloads) to {
                    actionScope.launchUi {
                        if (!mainVm.dialogRequests.confirm(
                                title = UiStrings.backup_save_full_confirm,
                                text = UiStrings.backup_full_credentials_warning,
                                confirmText = UiStrings.backup_save_continue,
                            )
                        ) return@launchUi
                        FolderUtils.saveBackupToDownloads(
                            create = vm::exportBackup,
                            delete = FolderUtils::deleteSharedFile,
                        ) { file ->
                            MainActivity.awaitCurrentResumed().saveFileToDownloads(file)
                        }
                    }
                },
            )
        )
    }

    val scrollKey = rememberSaveable { mutableIntStateOf(0) }
    val scrollState = useScrollBehaviorState(scrollKey)
    val miuixScrollBehavior = MiuixScrollBehavior()
    ResetPageScrollOnRequest(BottomNavItem.Settings) {
        scrollKey.intValue++
    }
    return ScaffoldExt(
        navItem = BottomNavItem.Settings,
        modifier = Modifier.nestedScroll(miuixScrollBehavior.nestedScrollConnection),
        topBar = {
            PerfTopAppBar(
                titleText = stringResource(R.string.settings_title),
                miuixScrollBehavior = miuixScrollBehavior,
            )
        },
    ) { contentPadding ->
        Column(
            modifier = Modifier
                .verticalScroll(scrollState)
                .padding(contentPadding)
        ) {

            PreferenceGroup(title = stringResource(R.string.settings_general), showTop = false) {
                var showToastSettingsDlg by rememberSaveable { mutableStateOf(false) }
                var showLiveDurationDlg by rememberSaveable { mutableStateOf(false) }
                if (showLiveDurationDlg) {
                    var value by rememberSaveable { mutableStateOf(store.resolveActionTipLiveDurationSec().toString()) }
                    val parsedSec = value.toIntOrNull()
                    val validSec = parsedSec != null &&
                        parsedSec in ActionTipNotif.MIN_DURATION_SEC..ActionTipNotif.MAX_DURATION_SEC
                    PerfAlertDialog(
                        properties = DialogProperties(dismissOnClickOutside = false),
                        title = { Text(text = stringResource(R.string.action_tip_live_duration_title)) },
                        text = {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                TextField(
                                    value = value,
                                    onValueChange = { newValue ->
                                        value = newValue.filter(Char::isDigit).take(3)
                                    },
                                    label = stringResource(
                                        R.string.action_tip_duration_bounds,
                                        ActionTipNotif.MIN_DURATION_SEC,
                                        ActionTipNotif.MAX_DURATION_SEC,
                                    ),
                                    useLabelAsPlaceholder = true,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .autoFocus(),
                                )
                                Text(
                                    text = stringResource(R.string.action_tip_duration_hint),
                                    modifier = Modifier.padding(top = 8.dp),
                                    style = MiuixTheme.textStyles.body2,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                        },
                        onDismissRequest = { showLiveDurationDlg = false },
                        confirmButton = {
                            TextButton(
                                text = stringResource(R.string.action_confirm),
                                enabled = validSec,
                                onClick = {
                                    if (parsedSec != null && parsedSec != store.resolveActionTipLiveDurationSec()) {
                                        AppStore.updateSettings {
                                            it.copy(actionTipLiveDurationSec = parsedSec)
                                        }
                                        toast(UiStrings.action_tip_duration_set(parsedSec))
                                    }
                                    showLiveDurationDlg = false
                                },
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.textButtonColorsPrimary(),
                            )
                        },
                        dismissButton = {
                            TextButton(
                                text = stringResource(R.string.action_cancel),
                                onClick = { showLiveDurationDlg = false },
                                modifier = Modifier.weight(1f),
                            )
                        },
                    )
                }
                TextSwitch(
                    title = stringResource(R.string.action_toast),
                    subtitle = store.actionToast,
                    checked = store.toastWhenClick,
                    onClickLabel = stringResource(R.string.action_toast_dialog_open),
                    onClick = {
                        showToastInputDlg = true
                    },
                    suffixIcon = {
                        PerfIconButton(
                            imageVector = PerfIcon.PageInfo,
                            contentDescription = stringResource(R.string.toast_settings),
                            onClickLabel = stringResource(R.string.toast_settings_dialog_open),
                            onClick = { showToastSettingsDlg = !showToastSettingsDlg },
                            tint = if (showToastSettingsDlg) MiuixTheme.colorScheme.primary else LocalContentColor.current,
                        )
                    },
                    onCheckedChange = { enabled ->
                        AppStore.updateSettings { it.copy(toastWhenClick = enabled) }
                    })

                AnimatedVisibility(visible = showToastSettingsDlg) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 12.dp, end = 12.dp, bottom = 8.dp)
                            .clip(li.gkd.app.ui.style.GkShapes.panel)
                            .background(MiuixTheme.colorScheme.surfaceContainerHigh),
                    ) {
                        TextMenu(
                            title = stringResource(R.string.toast_style),
                            option = store.resolveActionTipStyle(),
                            onOptionChange = { option ->
                                val style = option as ActionTipStyleOption
                                AppStore.updateSettings {
                                    it.copy(
                                        actionTipStyle = style.value,
                                        useSystemToast = style == ActionTipStyleOption.SystemToast,
                                    )
                                }
                            },
                        )
                        if (store.resolveActionTipStyle() == ActionTipStyleOption.LiveNotif) {
                            TextMenu(
                                title = stringResource(R.string.action_tip_duration),
                                option = ActionTipLiveDurationOption.resolve(
                                    store.resolveActionTipLiveDurationSec(),
                                ),
                                onOptionChange = { option ->
                                    AppStore.updateSettings {
                                        it.copy(
                                            actionTipLiveDurationSec = (option as ActionTipLiveDurationOption).value,
                                        )
                                    }
                                },
                            )
                            SettingItem(
                                title = stringResource(R.string.action_tip_custom_duration),
                                subtitle = stringResource(
                                    R.string.action_tip_duration_current,
                                    stringResource(R.string.action_tip_duration_seconds, store.resolveActionTipLiveDurationSec()),
                                    ActionTipNotif.MIN_DURATION_SEC,
                                    ActionTipNotif.MAX_DURATION_SEC,
                                ),
                                onClick = { showLiveDurationDlg = true },
                            )
                        }
                        SettingItem(
                            title = stringResource(R.string.action_tip_style_guide),
                            subtitle = stringResource(R.string.action_tip_style_guide_summary),
                            onClick = {
                                scope.launchUi {
                                    mainVm.dialogRequests.showMessage(
                                        title = UiStrings.action_tip_style_guide_title,
                                        text = UiStrings.action_tip_style_guide_body,
                                    )
                                }
                            },
                        )
                        SettingItem(
                            title = stringResource(R.string.action_tip_live_settings),
                            subtitle = stringResource(R.string.action_tip_live_settings_summary),
                            onClick = throttle {
                                if (!ActionTipNotif.openPromotedSettings()) {
                                    toast(UiStrings.action_tip_live_settings_unavailable)
                                }
                            },
                        )
                        SettingItem(
                            title = stringResource(R.string.action_tip_test_send),
                            subtitle = stringResource(R.string.action_tip_test_summary),
                            onClick = throttle {
                                scope.launchUi {
                                    if (store.resolveActionTipStyle() == ActionTipStyleOption.LiveNotif) {
                                        if (!mainVm.permissionRequests.ensurePermissions(
                                                PermissionStates.notification,
                                            )
                                        ) return@launchUi
                                    }
                                    val sample = ActionToastTemplate.render(
                                        store.actionToast, UiStrings.action_tip_sample_rule, UiStrings.action_tip_sample_group, 1L
                                    )
                                    val result = showActionTip(sample)
                                    if (result != null) {
                                        toast(UiStrings.action_tip_test_live_sent)
                                        if (result.canPostPromoted == false) {
                                            ActionTipNotif.openPromotedSettings()
                                        }
                                    } else {
                                        toast(UiStrings.action_tip_test_sent)
                                    }
                                }
                            },
                        )
                        TextSwitch(
                            title = stringResource(R.string.track_overlay),
                            subtitle = stringResource(R.string.track_overlay_location_hint),
                            checked = TrackService.isRunning.collectAsStateWithLifecycle().value,
                            onCheckedChange = vm.scope.launchUiAction<Boolean> { enabled ->
                                if (enabled) {
                                    if (!mainVm.dialogRequests.confirm(
                                            title = UiStrings.usage_notice,
                                            text = UiStrings.track_overlay_usage_description,
                                            confirmText = UiStrings.action_continue,
                                        )
                                    ) return@launchUiAction
                                    if (!mainVm.permissionRequests.ensurePermissions(
                                            PermissionStates.foregroundServiceSpecialUse,
                                            PermissionStates.notification,
                                            PermissionStates.drawOverlays,
                                        )
                                    ) return@launchUiAction
                                }
                                if (enabled) TrackService.start() else TrackService.stop()
                            }
                        )
                    }
                }

                TextSwitch(
                    title = stringResource(R.string.notification_text),
                    subtitle = notificationTextSubtitle(
                        useCustomText = store.useCustomNotifText,
                        customTitle = store.customNotifTitle,
                        customText = store.customNotifText,
                    ),
                    checked = store.useCustomNotifText,
                    onClickLabel = stringResource(R.string.notification_text_edit_open),
                    onClick = { showNotifTextInputDlg = true },
                    suffixIcon = {
                        GkIcon(
                            imageVector = GkIcons.Edit,
                            modifier = Modifier.padding(end = 4.dp).size(18.dp),
                            tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                        )
                    },
                    onCheckedChange = { enabled ->
                        AppStore.updateSettings { s -> s.copy(useCustomNotifText = enabled) }
                    })

                TextSwitch(
                    title = stringResource(R.string.hide_from_recents),
                    subtitle = stringResource(R.string.hide_from_recents_description),
                    checked = store.excludeFromRecents,
                    onCheckedChange = vm.scope.launchUiAction<Boolean> { enabled ->
                        if (enabled) {
                            if (!mainVm.dialogRequests.confirm(
                                title = UiStrings.hide_from_recents,
                                text = UiStrings.hide_from_recents_warning,
                                confirmText = UiStrings.action_continue,
                            )) return@launchUiAction
                        }
                        AppStore.updateSettings { s -> s.copy(excludeFromRecents = enabled) }
                    })
            }

            val lazyOn by remember {
                storeFlow.map { it.enableBlockA11yAppList }.debounce(300)
                    .stateIn(scope, SharingStarted.Eagerly, storeFlow.value.enableBlockA11yAppList)
            }.collectAsStateWithLifecycle()
            val privilegeOk = privilegeContextFlow.collectAsStateWithLifecycle().value != null
            PreferenceGroup(title = stringResource(R.string.a11y_label)) {
                TextSwitch(
                    title = stringResource(R.string.service_partial_disable),
                    subtitle = stringResource(R.string.service_partial_disable_description),
                    checked = store.enableBlockA11yAppList && privilegeOk,
                    onCheckedChange = vm.scope.launchUiAction<Boolean> { enabled ->
                        if (enabled) {
                            showA11yBlockDlg = true
                        } else {
                            AppStore.updateSettings { s -> s.copy(enableBlockA11yAppList = false) }
                            fixRestartAutomatorService()
                        }
                    },
                )
                AnimatedVisibility(visible = lazyOn) {
                    SettingItem(title = stringResource(R.string.whitelist_title), onClickLabel = stringResource(R.string.a11y_whitelist_open), onClick = {
                        mainVm.navigatePage(BlockA11yAppListRoute)
                    })
                }
            }

            val shaderOk = isRuntimeShaderSupported()
            val blurEnabled = rememberMiuixBlurEnabled(true, store.miuixBlurPreference)
            val appearance = homeAppearance(store.useFloatingNavBar, blurEnabled,
                store.enableLiquidGlass, shaderOk)
            PreferenceGroup(title = stringResource(R.string.settings_appearance)) {
                TextMenu(
                    title = stringResource(R.string.settings_dark_mode),
                    option = DarkThemeOption.objects.findOption(store.enableDarkTheme),
                    onOptionChange = {
                        vm.setDarkTheme(it.value)
                    }
                )

                if (AndroidTarget.S) {
                    TextSwitch(
                        title = stringResource(R.string.dynamic_colors),
                        checked = store.enableDynamicColor,
                        onCheckedChange = { vm.setDynamicColor(it) }
                    )
                }

                TextMenu(
                    title = stringResource(R.string.settings_blur),
                    option = MiuixBlurModeOption.forPreference(store.miuixBlurPreference),
                    onOptionChange = { vm.setMiuixBlurPreference(it.value) },
                )
                TextSwitch(
                    title = stringResource(R.string.settings_floating_nav_bar),
                    subtitle = stringResource(R.string.settings_floating_nav_bar_hint),
                    checked = appearance.floating,
                    onCheckedChange = { vm.setFloatingNavBar(it) },
                )
                TextSwitch(
                    title = stringResource(R.string.settings_liquid_glass),
                    subtitle = when {
                        !shaderOk -> stringResource(R.string.settings_liquid_glass_unsupported)
                        !appearance.glassAvailable -> stringResource(R.string.settings_liquid_glass_requires_blur)
                        else -> stringResource(R.string.settings_liquid_glass_hint)
                    },
                    checked = appearance.glass,
                    enabled = appearance.glassAvailable,
                    onCheckedChange = { vm.setLiquidGlass(it) },
                )
                if (AndroidTarget.TIRAMISU) {
                    TextSwitch(
                        title = stringResource(R.string.settings_predictive_back),
                        subtitle = stringResource(R.string.settings_predictive_back_hint),
                        checked = store.enablePredictiveBack,
                        onCheckedChange = { enabled ->
                            vm.setPredictiveBack(enabled)
                            context.recreate()
                        },
                    )
                }
            }

            PreferenceGroup(title = stringResource(R.string.settings_other)) {
                SettingItem(title = stringResource(R.string.advanced_settings), onClick = {
                    mainVm.navigatePage(AdvancedPageRoute)
                })
                SettingItem(title = stringResource(R.string.backup_restore), onClick = {
                    showBackupDlg = true
                })

                SettingItem(title = stringResource(R.string.about_title), onClick = {
                    mainVm.navigatePage(AboutRoute)
                })
            }

            Spacer(modifier = Modifier.height(EmptyHeight))
        }
    }
}

@Composable
private fun notificationTextSubtitle(
    useCustomText: Boolean,
    customTitle: String,
    customText: String,
): String {
    // 必须在条件分支前无条件收集，避免 useCustomText 切换时改变 composable 调用点数量（违反 Compose 钩子规则）
    val ruleSummary by SubscriptionState.ruleSummaryFlow.collectAsStateWithLifecycle()
    val actionCount by actionCountFlow.collectAsStateWithLifecycle()
    if (!useCustomText) return ruleSummary.statusText(actionCount)
    val title = customTitle.replaceNotificationTemplate(ruleSummary, actionCount)
    val text = customText.replaceNotificationTemplate(ruleSummary, actionCount)
    return listOf(title, text)
        .map { it.lineSequence().joinToString(" ").trim() }
        .filter { it.isNotEmpty() }
        .joinToString(" · ")
}

@Composable
private fun BlockA11yDialog(onDismissRequest: () -> Unit) = GkFullscreenDialog(onDismissRequest) {
    val mainVm = MainViewModel.requireCurrent()
    val statusRunning by StatusService.isRunning.collectAsStateWithLifecycle()
    val privilegeContext by privilegeContextFlow.collectAsStateWithLifecycle()
    val ignoreBatteryOptimizations by PermissionStates.ignoreBatteryOptimizations.stateFlow.collectAsStateWithLifecycle()
    val context = LocalActivity.current as MainActivity
    Scaffold(
        containerColor = MiuixTheme.colorScheme.surface,
        topBar = {
            PerfTopAppBar(
                titleText = stringResource(R.string.service_partial_disable),
                navigationIcon = {
                    PerfIconButton(
                        imageVector = PerfIcon.Close,
                        onClickLabel = stringResource(R.string.dialog_close),
                        onClick = onDismissRequest,
                    )
                },
            )
        },
        bottomBar = {
            GkBottomActionBar {
                Spacer(modifier = Modifier.weight(1f))
                TextButton(
                    text = stringResource(R.string.action_continue),
                    enabled = privilegeContext != null && statusRunning && ignoreBatteryOptimizations,
                    onClick = {
                        onDismissRequest()
                        // 用 mainVm 的 scope（不随弹窗销毁而取消），保证延迟写入真正执行
                        mainVm.scope.launchUi {
                            delay(200)
                            AppStore.updateSettings { it.copy(enableBlockA11yAppList = true) }
                        }
                    },
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                )
            }
        },
    ) { contentPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(contentPadding)
                .padding(horizontal = itemHorizontalPadding)
        ) {
            GkProvideTextStyle(MiuixTheme.textStyles.body2) {
                Text(text = stringResource(R.string.a11y_partial_disable_help))
                Spacer(modifier = Modifier.height(16.dp))
                Text(text = stringResource(R.string.usage_notice), style = MiuixTheme.textStyles.title3)
                Column(
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    RequiredTextItem(text = stringResource(R.string.a11y_partial_disable_touch_warning))
                    RequiredTextItem(text = stringResource(R.string.a11y_other_services_warning))
                    RequiredTextItem(text = stringResource(R.string.a11y_background_running_warning))
                }
                Spacer(modifier = Modifier.height(16.dp))
                Text(text = stringResource(R.string.usage_requirements), style = MiuixTheme.textStyles.title3)
                Column(
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    RequiredTextItem(
                        text = stringResource(R.string.a11y_shizuku_authorization),
                        enabled = privilegeContext == null,
                        imageVector = if (privilegeContext != null) PerfIcon.Check else PerfIcon.ArrowForward,
                        onClick = {
                            onDismissRequest()
                            mainVm.navigatePage(PrivilegeServiceRoute)
                        },
                    )
                    RequiredTextItem(
                        text = stringResource(R.string.persistent_notification_enable),
                        enabled = !statusRunning,
                        imageVector = if (statusRunning) PerfIcon.Check else PerfIcon.ArrowForward,
                        onClick = {
                            mainVm.scope.launchUi {
                                mainVm.enableStatusService()
                            }
                        },
                    )
                    RequiredTextItem(
                        text = stringResource(R.string.a11y_battery_unrestricted_requirement),
                        enabled = !ignoreBatteryOptimizations,
                        imageVector = if (ignoreBatteryOptimizations) PerfIcon.Check else PerfIcon.ArrowForward,
                        onClickLabel = stringResource(R.string.battery_optimization_settings_open),
                        onClick = {
                            mainVm.scope.launchUi {
                                mainVm.permissionRequests.ensurePermissions(
                                    PermissionStates.ignoreBatteryOptimizations
                                )
                            }
                        },
                    )
                    RequiredTextItem(
                        text = stringResource(R.string.optional_action_label, stringResource(R.string.autostart_allow)),
                        enabled = true,
                        imageVector = PerfIcon.OpenInNew,
                        onClickLabel = stringResource(R.string.app_details_open),
                        onClick = {
                            openAppDetailsSettings()
                        },
                    )
                    RequiredTextItem(
                        text = stringResource(R.string.optional_action_label, stringResource(R.string.recents_lock)),
                        enabled = true,
                        imageVector = PerfIcon.OpenInNew,
                        onClickLabel = stringResource(R.string.app_details_open),
                        onClick = {
                            val pc = privilegeContextFlow.value
                            if (pc != null) {
                                pc.keyevent(KeyEvent.KEYCODE_APP_SWITCH)
                            } else {
                                toast(UiStrings.a11y_shizuku_required)
                            }
                        },
                    )
                }
                Spacer(modifier = Modifier.height(16.dp))
                Text(text = stringResource(R.string.a11y_start_unreliable_warning))
            }
            Spacer(modifier = Modifier.height(EmptyHeight))
        }
    }
}

@Composable
private fun RequiredTextItem(
    text: String,
    imageVector: ImageVector? = null,
    enabled: Boolean = false,
    onClick: (() -> Unit)? = null,
    onClickLabel: String? = null,
) {
    Row(
        modifier = Modifier
            .squircleClip(cornerRadius = 4.dp)
            .run {
                if (onClick != null) {
                    clickable(
                        enabled = enabled,
                        onClick = throttle(onClick),
                        onClickLabel = onClickLabel
                    )
                } else {
                    this
                }
            }
            .fillMaxWidth()
            .heightIn(min = if (onClick != null) 48.dp else 0.dp)
            .padding(horizontal = 4.dp, vertical = if (onClick != null) 4.dp else 0.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(modifier = Modifier.weight(1f)) {
            val lineHeightDp = LocalDensity.current.let { MiuixTheme.textStyles.main.lineHeightDp(it) }
            Spacer(
                modifier = Modifier
                    .padding(vertical = (lineHeightDp - 4.dp) / 2)
                    .clip(CircleShape)
                    .background(MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    .size(4.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(text = text, modifier = Modifier.weight(1f))
        }
        if (imageVector != null) {
            // Measure the trailing slot before the weighted text; long guidance must not hide it.
            PerfIcon(
                imageVector = imageVector,
                modifier = Modifier.padding(start = 8.dp).iconTextSize(),
            )
        }
    }
}
