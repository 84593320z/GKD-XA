package li.gkd.app.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import li.gkd.app.MainViewModel
import li.gkd.app.R
import li.gkd.app.ui.component.GkPageScaffold
import li.gkd.app.ui.component.PerfIcon
import li.gkd.app.ui.component.PerfIconButton
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.nav.core.NavKey
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.IOException

@Serializable
data object LicensesRoute : NavKey

// Limit each lazy row's text layout even for a multi-megabyte dependency catalog.
internal fun licenseTextBlocks(text: String): List<String> = buildList {
    var start = 0
    while (start < text.length) {
        var end = minOf(start + 4096, text.length)
        if (end < text.length) {
            // Bound the backwards scan too, even when the whole file is a single line.
            var nextLine = end
            while (nextLine > start && text[nextLine - 1] != '\n') nextLine--
            if (nextLine > start) end = nextLine
            else if (text[end - 1].isHighSurrogate()) end--
        }
        add(text.substring(start, end))
        start = end
    }
}

private val licenseFiles = listOf(
    "GPL-3.0-LICENSE" to R.string.open_source_license_gpl,
    "Apache-2.0-LICENSE" to R.string.open_source_license_apache,
    "miuix-NOTICE.txt" to R.string.open_source_license_notice,
    "material-icons-NOTICE.txt" to null,
    "dependency-attributions.txt" to R.string.open_source_license_attributions,
    "third-party-NOTICES.txt" to R.string.open_source_license_dependency_notices,
)

@Composable
fun LicensesPage() {
    val mainVm = MainViewModel.requireCurrent()
    val assets = LocalContext.current.assets
    val documents by produceState<Map<String, List<String>?>?>(initialValue = null, assets) {
        value = withContext(Dispatchers.IO) {
            licenseFiles.associate { (fileName, _) ->
                fileName to try {
                    assets.open(fileName).bufferedReader().use { licenseTextBlocks(it.readText()) }
                } catch (_: IOException) {
                    null
                }
            }
        }
    }

    GkPageScaffold(
        title = stringResource(R.string.open_source_licenses),
        navigationIcon = {
            PerfIconButton(imageVector = PerfIcon.ArrowBack, onClick = mainVm::popPage)
        },
    ) { contentPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(contentPadding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (documents == null) {
                item {
                    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
            } else {
                licenseFiles.forEach { (file, titleId) ->
                    item(key = file) {
                        val title = titleId?.let { stringResource(it) } ?: "AndroidX Compose Material Icons"
                        Text(text = title, style = MiuixTheme.textStyles.headline1)
                    }
                    val blocks = documents?.get(file)
                    if (blocks.isNullOrEmpty()) {
                        item { Text(stringResource(R.string.license_read_failed)) }
                    } else {
                        items(blocks.size, key = { "$file/$it" }) { index ->
                            Text(text = blocks[index], style = MiuixTheme.textStyles.body2)
                        }
                    }
                }
            }
        }
    }
}
