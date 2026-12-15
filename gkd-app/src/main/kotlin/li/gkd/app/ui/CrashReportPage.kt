package li.gkd.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.serialization.Serializable
import li.gkd.app.MainViewModel
import li.gkd.app.core.state.Loadable
import li.gkd.app.data.CrashData
import li.gkd.app.text.UiStrings
import li.gkd.app.ui.component.GkActionButton
import li.gkd.app.ui.component.GkAlertDialog
import li.gkd.app.ui.component.GkBottomActionBar
import li.gkd.app.ui.component.GkCopyTextCard
import li.gkd.app.ui.component.GkEmptyState
import li.gkd.app.ui.component.GkFixedTimeText
import li.gkd.app.ui.component.GkIconButton
import li.gkd.app.ui.component.GkIcons
import li.gkd.app.ui.component.GkPageBottomSpace
import li.gkd.app.ui.component.GkPageScaffold
import li.gkd.app.ui.component.GkTopAppBar
import li.gkd.app.ui.component.rememberListScrollState
import li.gkd.app.ui.share.launchUi
import li.gkd.app.ui.share.safeUiErrorMessage
import li.gkd.app.ui.style.GkUi
import li.gkd.app.ui.style.scaffoldPadding
import li.gkd.app.ui.style.surfaceCardColors
import li.gkd.app.util.ISSUES_URL
import li.gkd.app.util.TimeUtils.throttle
import li.gkd.app.util.ToastUtils.toast
import li.gkd.app.util.format
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.nav.core.NavKey
import top.yukonga.miuix.kmp.theme.MiuixTheme


@Serializable
data object CrashReportRoute : NavKey

@Composable
fun CrashReportPage() {
    val mainVm = MainViewModel.requireCurrent()
    val vm = viewModel { CrashReportVm(mainVm.takeCrashDataList()) }
    val actionScope = vm.scope
    val crashDataState by vm.crashDataState.collectAsStateWithLifecycle()
    val crashDataList = crashDataState.value.orEmpty()
    val pageScrollState = rememberListScrollState()
    val scrollBehavior = pageScrollState.scrollBehavior
    val listState = pageScrollState.listState
    pageScrollState.ResetOnChange(crashDataList.isNotEmpty())
    GkPageScaffold(
        externalScrollBehavior = scrollBehavior,
        topBar = {
            GkTopAppBar(
                color = barColor,
                scrollBehavior = scrollBehavior,
                navigationIcon = {
                    GkIconButton(
                        imageVector = GkIcons.ArrowBack,
                        onClick = mainVm::popPage,
                    )
                },
                titleText = UiStrings.crash_reports,
                actions = {
                    if (crashDataList.isNotEmpty()) {
                        GkIconButton(
                            imageVector = GkIcons.Delete,
                            contentDescription = UiStrings.crash_reports_clear,
                            onClick = throttle {
                                actionScope.launchUi {
                                    if (!mainVm.dialogRequests.confirm(
                                        title = UiStrings.crash_reports_clear,
                                        text = UiStrings.crash_reports_clear_confirmation,
                                        error = true,
                                    )) return@launchUi
                                    vm.deleteAllCrashes()
                                    toast(UiStrings.delete_success)
                                }
                            },
                        )
                    }
                },
            )
        },
        bottomBar = {
            if (crashDataList.isNotEmpty()) {
                GkBottomActionBar {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = GkUi.PageHorizontal),
                        horizontalArrangement = Arrangement.spacedBy(GkUi.SectionGap),
                    ) {
                        GkActionButton(
                            modifier = Modifier.weight(1f),
                            onClick = throttle { mainVm.openUrl(ISSUES_URL) },
                        ) {
                            Text(text = UiStrings.feedback_report)
                        }
                        GkActionButton(
                            modifier = Modifier.weight(1f),
                            onClick = { mainVm.shareLog.show() },
                        ) {
                            Text(text = UiStrings.logs_export)
                        }
                    }
                }
            }
        },
    ) { contentPadding ->
        LazyColumn(
            modifier = Modifier
                .scaffoldPadding(contentPadding)
                .fillMaxSize(),
            state = listState,
            contentPadding = PaddingValues(top = GkUi.SectionGap / 2),
            verticalArrangement = Arrangement.spacedBy(GkUi.SectionGap),
        ) {
            items(
                items = crashDataList,
                key = { it.id },
            ) { crashData ->
                CrashReportCard(
                    crashData = crashData,
                    onClick = { vm.showCrash(crashData) },
                )
            }
            item(key = "crash-report-footer") {
                if (crashDataList.isEmpty() && crashDataState is Loadable.Loading) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(GkUi.SectionGap),
                    ) {
                        CircularProgressIndicator()
                        Text(UiStrings.loading_progress, style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    }
                } else if (crashDataList.isEmpty()) {
                    GkEmptyState(
                        text = (crashDataState as? Loadable.Failure)?.cause
                            ?.let { safeUiErrorMessage(it, UiStrings.data_load_failed) }
                            ?: UiStrings.crash_reports_empty,
                    )
                }
                GkPageBottomSpace()
            }
        }
    }

    vm.selectedCrash?.let { crashData ->
        CrashReportDialog(
            crashData = crashData,
            onDismiss = { vm.dismissCrash() },
            onDelete = throttle {
                vm.dismissCrash()
                mainVm.confirmDelete(
                    title = UiStrings.crash_report_delete,
                    text = UiStrings.crash_report_delete_confirmation,
                ) {
                    vm.deleteCrash(crashData)
                    toast(UiStrings.delete_success)
                }
            },
        )
    }
}

@Composable
private fun CrashReportDialog(
    crashData: CrashData,
    onDismiss: () -> Unit,
    onDelete: () -> Unit,
) {
    val exceptionName = crashData.name.substringAfterLast('.').ifBlank { UiStrings.exception_unknown }
    val supportingColor = MiuixTheme.colorScheme.onSurfaceVariantSummary
    GkAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = exceptionName) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                crashData.message?.takeIf { it.isNotBlank() }?.let { message ->
                    Text(text = message, style = MiuixTheme.textStyles.body2)
                }
                Text(
                    text = UiStrings.crash_device_description(crashData.device),
                    style = MiuixTheme.textStyles.footnote1,
                    color = supportingColor,
                )
                Text(
                    text = UiStrings.android_version_description(crashData.androidVersionName, crashData.androidVersionCode),
                    style = MiuixTheme.textStyles.footnote1,
                    color = supportingColor,
                )
                Text(
                    text = UiStrings.crash_app_description(crashData.versionName, crashData.versionCode),
                    style = MiuixTheme.textStyles.footnote1,
                    color = supportingColor,
                )
                Text(
                    text = UiStrings.crash_thread_description(crashData.thread),
                    style = MiuixTheme.textStyles.footnote1,
                    color = supportingColor,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = UiStrings.stack_trace,
                    style = MiuixTheme.textStyles.subtitle,
                )
                GkCopyTextCard(
                    text = crashData.stackTrace,
                    modifier = Modifier.heightIn(max = 320.dp),
                    containerColor = MiuixTheme.colorScheme.surfaceContainerHighest,
                    contentColor = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    textStyle = MiuixTheme.textStyles.footnote1,
                )
            }
        },
        confirmButton = {
            GkActionButton(onClick = onDismiss) {
                Text(text = UiStrings.action_close)
            }
        },
        dismissButton = {
            GkActionButton(onClick = onDelete, contentColor = MiuixTheme.colorScheme.error) {
                Text(text = UiStrings.crash_report_delete)
            }
        },
    )
}

@Composable
private fun CrashReportCard(
    crashData: CrashData,
    onClick: () -> Unit,
) {
    val exceptionName = crashData.name.substringAfterLast('.').ifBlank { UiStrings.exception_unknown }
    val message = crashData.message?.takeIf { it.isNotBlank() }
    val timeText = remember(crashData.mtime) {
        crashData.mtime.format("yyyy-MM-dd HH:mm:ss")
    }
    val supportingColor = MiuixTheme.colorScheme.onSurfaceVariantSummary
    Card(
        modifier = Modifier
            .padding(horizontal = GkUi.PageHorizontal)
            .fillMaxWidth(),
        colors = surfaceCardColors,
        showIndication = true,
        onClick = onClick,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(GkUi.ContentPadding),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = exceptionName,
                style = MiuixTheme.textStyles.body1,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = message ?: UiStrings.exception_message_empty,
                style = MiuixTheme.textStyles.body2,
                color = if (message == null) {
                    MiuixTheme.colorScheme.onSurfaceVariantActions
                } else {
                    MiuixTheme.colorScheme.onSurface
                },
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = UiStrings.crash_version_thread(crashData.versionName, crashData.versionCode, crashData.thread),
                    style = MiuixTheme.textStyles.footnote1,
                    color = supportingColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                GkFixedTimeText(
                    text = timeText,
                    style = MiuixTheme.textStyles.footnote1,
                    color = supportingColor,
                )
            }
        }
    }
}
