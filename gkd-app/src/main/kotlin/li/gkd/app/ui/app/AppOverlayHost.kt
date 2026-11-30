package li.gkd.app.ui.app

import li.gkd.app.MainViewModel

import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import li.gkd.app.text.UiStrings
import li.gkd.app.priv.AutomationService
import li.gkd.app.priv.uiAutomationOccupiedFlow
import li.gkd.app.service.A11yService
import li.gkd.app.ui.PrivilegeServiceRoute
import li.gkd.app.ui.component.GkAlertDialog
import li.gkd.app.ui.component.GkTermsAcceptDialog
import li.gkd.app.util.ToastUtils.toast

@Composable
fun AppOverlayHost() {
    val mainVm = MainViewModel.requireCurrent()
    if (!mainVm.termsAcceptedFlow.collectAsStateWithLifecycle().value) {
        GkTermsAcceptDialog()
    } else {
        // Sheet
        mainVm.subsSheet.Render()

        // Dialog
        UiAutomationAlreadyRegisteredDlg()
        AccessRestrictedSettingsDlg()
        mainVm.dialogRequests.Render()
        mainVm.githubUpload.Render()
        mainVm.updateStatus?.UpgradeDialog()
        mainVm.subsLinkDialog.Render()
        mainVm.ruleGroupState.Render()
        mainVm.ruleControlDialog.Render()
        mainVm.textDialog.Render()
        mainVm.shareLog.Render()
    }
}

private class AccessRestrictedSettingsRequest

private val accessRestrictedSettingsRequests = MutableStateFlow<AccessRestrictedSettingsRequest?>(null)

fun showAccessRestrictedSettingsDialog() {
    // 合并未处理的提醒；处理后的新请求使用不同对象，避免状态合并时漏掉再次触发。
    accessRestrictedSettingsRequests.update { it ?: AccessRestrictedSettingsRequest() }
}

@Composable
private fun AccessRestrictedSettingsDlg() {
    val a11yRunning by A11yService.isRunning.collectAsStateWithLifecycle()
    val pendingRequest by accessRestrictedSettingsRequests.collectAsStateWithLifecycle()
    val request = pendingRequest
    val mainVm = MainViewModel.requireCurrent()
    val isPrivilegeServicePage = mainVm.topRoute is PrivilegeServiceRoute
    LaunchedEffect(request, isPrivilegeServicePage, a11yRunning) {
        if (request != null && (a11yRunning || isPrivilegeServicePage)) {
            val consumed = accessRestrictedSettingsRequests.compareAndSet(request, null)
            if (consumed && !a11yRunning) {
                toast(UiStrings.permission_reauthorize_to_unrestrict)
            }
        }
    }
    if (request != null && !isPrivilegeServicePage && !a11yRunning) {
        fun dismiss() = accessRestrictedSettingsRequests.compareAndSet(request, null)
        GkAlertDialog(
            title = {
                Text(text = UiStrings.permission_restricted)
            },
            text = {
                Text(text = UiStrings.restricted_settings_permission_description)
            },
            onDismissRequest = { dismiss() },
            confirmButton = {
                TextButton(
                    text = UiStrings.permission_go_grant,
                    onClick = {
                        if (dismiss()) mainVm.navigatePage(PrivilegeServiceRoute)
                    },
                )
            },
            dismissButton = {
                TextButton(
                    text = UiStrings.action_close,
                    onClick = { dismiss() },
                )
            },
        )
    }
}

@Composable
private fun UiAutomationAlreadyRegisteredDlg() {
    if (uiAutomationOccupiedFlow.collectAsStateWithLifecycle().value) {
        GkAlertDialog(
            onDismissRequest = {
                AutomationService.dismissOccupiedWarning()
            },
            title = { Text(text = UiStrings.startup_failed) },
            text = {
                Text(text = UiStrings.automation_service_occupied_description)
            },
            confirmButton = {
                TextButton(
                    text = UiStrings.action_understood,
                    onClick = {
                        AutomationService.dismissOccupiedWarning()
                    },
                )
            }
        )
    }
}
