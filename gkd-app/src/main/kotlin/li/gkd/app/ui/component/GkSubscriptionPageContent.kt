package li.gkd.app.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
import li.gkd.app.MainViewModel
import li.gkd.app.core.state.Loadable
import li.gkd.app.text.UiStrings
import li.gkd.app.ui.share.safeUiErrorMessage
import li.gkd.app.ui.style.GkUi
import li.gkd.app.ui.style.scaffoldPadding
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun <T : Any> GkSubscriptionPageContent(
    stateFlow: StateFlow<Loadable<T>>,
    retainContent: Boolean = false,
    content: @Composable (T) -> Unit,
) {
    val state by stateFlow.collectAsStateWithLifecycle()
    var lastReady by remember(stateFlow) { mutableStateOf<Loadable.Ready<T>?>(null) }
    val ready = state as? Loadable.Ready<T>
    if (!retainContent && ready != null) {
        SideEffect { lastReady = ready }
    }
    // An explicit removal may invalidate this page before its navigation exit ends.
    // Keep this purely visual snapshot; failures still render normally otherwise.
    when (val current = if (retainContent) lastReady ?: state else state) {
        Loadable.Loading -> SubscriptionStatePage()
        is Loadable.Failure -> SubscriptionStatePage(
            message = safeUiErrorMessage(current.cause, UiStrings.subscription_load_failed),
        )

        is Loadable.Ready -> content(current.value)
    }
}

@Composable
private fun SubscriptionStatePage(message: String? = null) {
    val mainVm = MainViewModel.requireCurrent()
    GkPageScaffold(
        title = UiStrings.subscription_title,
        navigationIcon = {
            GkIconButton(
                imageVector = GkIcons.ArrowBack,
                onClick = mainVm::popPage,
            )
        },
    ) { contentPadding ->
        Box(
            modifier = Modifier
                .scaffoldPadding(contentPadding)
                .fillMaxSize()
                .padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (message == null) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(GkUi.SectionGap),
                ) {
                    CircularProgressIndicator()
                    Text(UiStrings.config_loading, style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                }
            } else {
                Text(
                    text = message,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.error,
                )
            }
        }
    }
}


@Composable
internal fun GkSubscriptionLoadingState(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = GkUi.PageHorizontal, vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(GkUi.SectionGap),
    ) {
        CircularProgressIndicator()
        Text(UiStrings.config_loading, style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary, textAlign = TextAlign.Center)
    }
}
