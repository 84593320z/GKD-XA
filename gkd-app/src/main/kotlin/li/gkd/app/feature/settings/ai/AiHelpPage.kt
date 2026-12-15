package li.gkd.app.feature.settings.ai

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.serialization.Serializable
import li.gkd.app.MainViewModel
import li.gkd.app.R
import li.gkd.app.ui.component.GkIconButton
import li.gkd.app.ui.component.GkIcons
import li.gkd.app.ui.component.GkPageBottomSpace
import li.gkd.app.ui.component.GkPageScaffold
import li.gkd.app.ui.component.PreferenceGroup
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.nav.core.NavKey
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Serializable
data object AiHelpPageRoute : NavKey

private val HelpParagraphs = listOf(
    R.string.ai_help_setup to listOf(
        R.string.ai_help_enable,
        R.string.ai_help_configure,
        R.string.ai_help_select,
        R.string.ai_help_capture,
    ),
    R.string.ai_help_credits to listOf(
        R.string.ai_help_credit_intro,
        R.string.ai_help_credit_glm,
        R.string.ai_help_credit_siliconflow,
        R.string.ai_help_credit_qiniu,
        R.string.ai_help_credit_bailian,
        R.string.ai_help_credit_kimi,
        R.string.ai_help_test_connection,
    ),
    R.string.ai_help_generation to listOf(
        R.string.ai_help_capture_options,
        R.string.ai_help_request,
    ),
    R.string.ai_help_models to listOf(
        R.string.ai_help_model_input,
        R.string.ai_help_model_parameters,
    ),
    R.string.ai_help_privacy to listOf(
        R.string.ai_help_trusted_service,
        R.string.ai_help_logs,
    ),
)

@Composable
fun AiHelpPage() {
    val mainVm = MainViewModel.requireCurrent()

    GkPageScaffold(
        title = stringResource(R.string.ai_help_title),
        navigationIcon = {
            GkIconButton(
                imageVector = GkIcons.ArrowBack,
                onClick = { mainVm.popPage() },
            )
        },
    ) { contentPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(contentPadding),
        ) {
            HelpParagraphs.forEach { (section, lines) ->
                PreferenceGroup(title = stringResource(section)) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                    ) {
                        lines.forEach { line ->
                            Text(
                                text = stringResource(line),
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                modifier = Modifier.padding(bottom = 8.dp),
                            )
                        }
                    }
                }
            }
            GkPageBottomSpace()
        }
    }
}
