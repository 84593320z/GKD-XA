package li.gkd.app.feature.settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import li.gkd.app.META
import li.gkd.app.MainViewModel
import li.gkd.app.R
import li.gkd.app.store.AppStore
import li.gkd.app.store.AppStore.storeFlow
import li.gkd.app.text.UiStrings
import li.gkd.app.ui.component.GkPageBottomSpace
import li.gkd.app.ui.component.GkPageScaffold
import li.gkd.app.ui.component.GkRotatingLoadingIcon
import li.gkd.app.ui.component.GkSettingItem
import li.gkd.app.ui.component.TextMenu
import li.gkd.app.ui.component.PerfIcon
import li.gkd.app.ui.component.PerfIconButton
import li.gkd.app.ui.component.PreferenceGroup
import li.gkd.app.util.ISSUES_URL
import li.gkd.app.util.REPOSITORY_URL
import li.gkd.app.util.ShortUrlSet
import li.gkd.app.util.TimeUtils.throttle
import li.gkd.app.util.ToastUtils.toast
import li.gkd.app.util.UpdateChannelOption
import li.gkd.app.util.findOption
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.nav.core.NavKey
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Serializable
data object AboutRoute : NavKey

@Composable
fun AboutPage() {
    val mainVm = MainViewModel.requireCurrent()
    val store by storeFlow.collectAsStateWithLifecycle()
    val primaryColor = MiuixTheme.colorScheme.primary
    var showInfoDlg by rememberSaveable { mutableStateOf(false) }
    var showShareAppDlg by rememberSaveable { mutableStateOf(false) }

    AboutDialogs(
        showVersionInfo = showInfoDlg,
        onDismissVersionInfo = { showInfoDlg = false },
        showShareApp = showShareAppDlg,
        onDismissShareApp = { showShareAppDlg = false },
    )

    GkPageScaffold(
        title = UiStrings.about_title,
        navigationIcon = {
            PerfIconButton(imageVector = PerfIcon.ArrowBack, onClick = mainVm::popPage)
        },
        actions = {
            PerfIconButton(
                imageVector = PerfIcon.Share,
                contentDescription = UiStrings.settings_more_share_app,
                onClick = { showShareAppDlg = true },
            )
        },
    ) { contentPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(contentPadding),
            contentPadding = PaddingValues(top = 12.dp, bottom = 12.dp),
        ) {
            item(key = "identity") {
                Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier.size(100.dp).clipToBounds()
                                .clickable(onClickLabel = UiStrings.version_info, onClick = throttle { showInfoDlg = true }),
                            contentAlignment = Alignment.Center,
                        ) {
                            Image(
                                painter = painterResource(R.drawable.ic_launcher_foreground),
                                contentDescription = META.appName,
                                modifier = Modifier.requiredSize(220.dp),
                                colorFilter = ColorFilter.tint(MiuixTheme.colorScheme.onSurface),
                            )
                        }
                        Column(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .clickable(onClickLabel = UiStrings.version_info) { showInfoDlg = true }
                                .padding(vertical = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = META.appName,
                                style = MiuixTheme.textStyles.title1,
                                textAlign = TextAlign.Center,
                            )
                            Text(
                                text = META.versionName,
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
            }
            item(key = "project") {
                PreferenceGroup(title = UiStrings.settings_more_project) {
                    GkSettingItem(
                        title = UiStrings.source_code,
                        onClick = { mainVm.openUrl(REPOSITORY_URL) },
                    )
                    GkSettingItem(
                        title = stringResource(R.string.open_source_licenses),
                        onClick = { mainVm.navigatePage(LicensesRoute) },
                    )
                    if (META.isGkdChannel) {
                        GkSettingItem(
                            title = UiStrings.donate,
                            onClick = { mainVm.navigateWebPage(ShortUrlSet.URL10) },
                        )
                    }
                    GkSettingItem(
                        title = UiStrings.terms_of_use,
                        onClick = { mainVm.navigateWebPage(ShortUrlSet.URL12) },
                    )
                    GkSettingItem(
                        title = UiStrings.privacy_policy,
                        onClick = { mainVm.navigateWebPage(ShortUrlSet.URL11) },
                    )
                }
            }
            item(key = "feedback") {
                PreferenceGroup(title = UiStrings.feedback_title) {
                    GkSettingItem(
                        title = UiStrings.feedback_report,
                        onClick = throttle {
                            mainVm.viewModelScope.launch {
                                if (mainVm.dialogRequests.confirm(
                                        title = UiStrings.feedback_notice,
                                        dismissOnRequest = true,
                                        text = buildAnnotatedString {
                                            val highlightStyle = SpanStyle(
                                                fontWeight = FontWeight.Bold,
                                                color = primaryColor,
                                            )
                                            append(UiStrings.feedback_thanks_prefix)
                                            withStyle(style = highlightStyle) {
                                                append(UiStrings.feedback_scope)
                                            }
                                            append("\n\n")
                                            append(UiStrings.feedback_subscription_notice)
                                            withStyle(style = highlightStyle) {
                                                append(UiStrings.feedback_app_issue_prefix)
                                            }
                                            append(UiStrings.feedback_continue_suffix)
                                        },
                                        confirmText = UiStrings.action_continue,
                                    )
                                ) {
                                    mainVm.openUrl(ISSUES_URL)
                                }
                            }
                        },
                    )
                    GkSettingItem(
                        title = UiStrings.logs_export,
                        imageVector = PerfIcon.Share,
                        onClick = {
                            mainVm.shareLog.show()
                        },
                    )
                }
            }
            if (mainVm.updateStatus != null) {
                item(key = "updates") {
                    PreferenceGroup(title = UiStrings.action_update) {
                        TextMenu(
                            title = UiStrings.update_channel,
                            option = UpdateChannelOption.objects.findOption(store.updateChannel),
                        ) {
                            if (mainVm.updateStatus.checkUpdatingFlow.value) return@TextMenu
                            val selected = it
                            if (it.value == UpdateChannelOption.Beta.value) {
                                mainVm.viewModelScope.launch {
                                    if (mainVm.dialogRequests.confirm(
                                            title = UiStrings.version_channel,
                                            text = UiStrings.beta_channel_warning,
                                        )
                                    ) {
                                        AppStore.updateSettings { s -> s.copy(updateChannel = selected.value) }
                                    }
                                }
                            } else {
                                AppStore.updateSettings { s -> s.copy(updateChannel = selected.value) }
                            }
                        }
                        BasicComponent(
                            title = UiStrings.update_check,
                            onClick = throttle {
                                mainVm.updateStatus.checkUpdate(true)
                            },
                            endActions = {
                                GkRotatingLoadingIcon(
                                    loading = mainVm.updateStatus.checkUpdatingFlow
                                        .collectAsStateWithLifecycle().value,
                                )
                            },
                        )
                    }
                }
            }
            item(key = "bottom") {
                GkPageBottomSpace(height = 40.dp)
            }
        }
    }
}
