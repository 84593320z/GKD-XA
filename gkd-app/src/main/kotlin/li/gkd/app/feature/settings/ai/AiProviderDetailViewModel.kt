package li.gkd.app.feature.settings.ai

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModel
import li.gkd.app.data.settings.AiConfig

/** Keeps the sensitive unsaved API key in process memory, never in saved-instance Bundle state. */
class AiProviderDetailViewModel : ViewModel() {
    val selectedTab = mutableIntStateOf(0)
    private val drafts = mutableMapOf<String, MutableState<AiProviderDraft>>()
    private val providerBaselines = mutableMapOf<String, AiConfig>()
    private val requestTokens = mutableMapOf<String, Any>()

    private val AiProviderDetailRoute.draftKey: String
        get() = if (id == null) "create:$creationId:$protocol" else "provider:$id"

    fun draftState(route: AiProviderDetailRoute, initial: () -> AiProviderDraft): MutableState<AiProviderDraft> =
        drafts.getOrPut(route.draftKey) { mutableStateOf(initial()) }

    fun originalProvider(route: AiProviderDetailRoute, initial: () -> AiConfig?): AiConfig? {
        if (route.id == null) return null
        providerBaselines[route.draftKey]?.let { return it }
        return initial()?.also { providerBaselines[route.draftKey] = it }
    }

    fun updateOriginalProvider(route: AiProviderDetailRoute, provider: AiConfig) {
        if (route.id != null) providerBaselines[route.draftKey] = provider
    }

    // The config tab can be reopened while the previous request still runs in the page scope.
    fun requestToken(route: AiProviderDetailRoute): Any = Any().also { requestTokens[route.draftKey] = it }

    fun isCurrentRequest(route: AiProviderDetailRoute, token: Any): Boolean = requestTokens[route.draftKey] === token

    fun invalidateRequests(route: AiProviderDetailRoute) {
        requestTokens.remove(route.draftKey)
    }

    fun discardNewDraft(route: AiProviderDetailRoute) {
        providerBaselines.remove(route.draftKey)
        drafts.remove(route.draftKey)
        invalidateRequests(route)
    }
}
