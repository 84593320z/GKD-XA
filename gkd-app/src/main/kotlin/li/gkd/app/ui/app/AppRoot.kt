package li.gkd.app.ui.app

import li.gkd.app.MainViewModel
import li.gkd.app.R
import li.gkd.app.app
import li.gkd.app.recoveryPromptVisible

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.zIndex
import li.gkd.app.ui.style.AppTheme
import li.gkd.app.ui.component.GkActionButton
import li.gkd.app.ui.component.PerfAlertDialog
import top.yukonga.miuix.kmp.basic.Text

@Composable
fun AppRoot() {
    val mainVm = MainViewModel.requireCurrent()
    val showRecoveryPrompt by recoveryPromptVisible.collectAsStateWithLifecycle()
    AppTheme {
        Box(modifier = Modifier.fillMaxSize()) {
            MainNavigation()
            AppOverlayHost()
            mainVm.permissionRequests.Render(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .zIndex(1f),
            )
            if (showRecoveryPrompt) {
                PerfAlertDialog(
                    onDismissRequest = { recoveryPromptVisible.value = false },
                    title = { Text(stringResource(R.string.home_more_recovery_paused)) },
                    text = { Text(stringResource(R.string.home_more_recovery_message)) },
                    dismissButton = {
                        GkActionButton(onClick = { recoveryPromptVisible.value = false }) {
                            Text(stringResource(R.string.home_more_recovery_keep_paused))
                        }
                    },
                    confirmButton = {
                        GkActionButton(emphasized = true, onClick = app::resumeAutomaticRecovery) {
                            Text(stringResource(R.string.home_more_recovery_resume))
                        }
                    },
                )
            }
        }
    }
}
