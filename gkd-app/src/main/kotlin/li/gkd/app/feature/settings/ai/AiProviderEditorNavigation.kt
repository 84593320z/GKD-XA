package li.gkd.app.feature.settings.ai

import android.os.Bundle
import androidx.lifecycle.SavedStateHandle
import li.gkd.app.data.settings.AiConfig
import li.gkd.app.feature.settings.AdvancedPageRoute
import top.yukonga.miuix.kmp.nav.core.NavBackStack

/** Persist the draft through the route's identity; edits merge with the latest model list. */
internal fun AiProviderDetailRoute.saveDraft(
    draft: AiProviderDraft,
    replaceRoute: (AiProviderDetailRoute) -> Unit,
    expectedProvider: AiConfig? = null,
    add: (AiConfig) -> String? = { AiProviders.add(it) },
    mutate: AiProviderSnapshotMutation = AiProviders::mutateWithSnapshots,
): AiConfig? {
    if (id == null) {
        val created = draft.toProvider(AiConfig())
        val providerId = add(created) ?: return null
        replaceRoute(AiProviderDetailRoute(id = providerId))
        return created.copy(id = providerId)
    } else {
        val expected = expectedProvider?.takeIf { it.id == id } ?: return null
        return saveAiProviderDraft(expected, draft, mutate)
    }
}

private const val EDITOR_STATE = "aiProviderEditor"
private const val PROVIDER_ID = "providerId"
private const val HOME_TAB = "homeTab"

/** The main back stack lives in memory. Restore the saved editor and its settings/list parents. */
internal fun bindAiProviderEditorState(
    state: SavedStateHandle,
    backStack: NavBackStack,
    homeTab: () -> Int,
    restoreHomeTab: (Int) -> Unit,
) {
    val saved = state.remove<Bundle>(EDITOR_STATE)
    saved?.getString(PROVIDER_ID)?.let { id ->
        restoreHomeTab(saved.getInt(HOME_TAB))
        backStack.addAll(listOf(AdvancedPageRoute, AiProvidersPageRoute, AiProviderDetailRoute(id = id)))
    }
    // Snapshot the actual top entry so Back, removal or a later unsaved editor clears the checkpoint.
    state.setSavedStateProvider(EDITOR_STATE) {
        Bundle().apply {
            (backStack.lastOrNull() as? AiProviderDetailRoute)?.id?.let { id ->
                putString(PROVIDER_ID, id)
                putInt(HOME_TAB, homeTab())
            }
        }
    }
}
