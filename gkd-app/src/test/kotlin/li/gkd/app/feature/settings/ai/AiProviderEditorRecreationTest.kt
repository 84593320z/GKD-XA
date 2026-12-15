package li.gkd.app.feature.settings.ai

import android.app.Application
import android.os.Bundle
import android.os.Parcel
import androidx.activity.ComponentActivity
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import li.gkd.app.data.settings.AiConfig
import li.gkd.app.feature.settings.AdvancedPageRoute
import li.gkd.app.ui.home.HomeRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import top.yukonga.miuix.kmp.nav.core.navBackStackOf

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AiProviderEditorRecreationTest {
    class Host(handle: SavedStateHandle) : ViewModel() {
        val stack = navBackStackOf(HomeRoute)
        var homeTab = 0

        init {
            bindAiProviderEditorState(handle, stack, { homeTab }, { homeTab = it })
        }
    }

    private fun start(state: Bundle? = null) =
        Robolectric.buildActivity(ComponentActivity::class.java).create(state).start().resume()

    private fun ActivityController<ComponentActivity>.savedState(checkBytes: (ByteArray) -> Unit = {}): Bundle {
        val state = Bundle()
        pause().saveInstanceState(state).stop().destroy()
        val parcel = Parcel.obtain()
        return try {
            parcel.writeBundle(state)
            checkBytes(parcel.marshall())
            parcel.setDataPosition(0)
            parcel.readBundle(javaClass.classLoader)!!
        } finally {
            parcel.recycle()
        }
    }

    @Test
    fun latestConnectionTestOwnsResultsEvenIfTheDraftReturnsToItsInitialTarget() {
        val editor = AiProviderDetailViewModel()
        val route = AiProviderDetailRoute()
        var draft = AiProviderDraft.new(route.protocol).copy(apiUrl = "https://a.example")
        val config = draft.toProvider(AiConfig())
        val first = editor.requestToken(route)
        val second = editor.requestToken(route)
        assertFalse(editor.isCurrentRequest(route, first))
        assertTrue(editor.isCurrentRequest(route, second))
        draft = draft.edit { it.copy(apiUrl = "https://b.example") }
        editor.invalidateRequests(route)
        draft = draft.edit { it.copy(apiUrl = config.apiUrl) }
        assertTrue(draft.matches(config))
        assertNull(draft.applyTestModels(
            config, null, emptyList(), updateDraft = { error("Retired test") },
            isCurrentSession = { editor.isCurrentRequest(route, second) },
        ))
        val last = editor.requestToken(route)
        editor.discardNewDraft(route)
        assertFalse(editor.isCurrentRequest(route, last))
    }

    @Test
    fun newEditorsKeepSeparateDraftsAcrossNavigationAndActivityRecreation() {
        val activity = start()
        val host = ViewModelProvider(activity.get())[Host::class.java]
        val editor = ViewModelProvider(activity.get())[AiProviderDetailViewModel::class.java]
        val first = AiProviderDetailRoute()
        val anthropic = AiProviderDetailRoute(protocol = "anthropic")
        val another = AiProviderDetailRoute()
        assertNotEquals(first, another)
        assertNotEquals(first.creationId, another.creationId)
        val firstRequest = editor.requestToken(first)
        val anotherRequest = editor.requestToken(another)
        assertTrue(editor.isCurrentRequest(first.copy(), firstRequest))
        assertFalse(editor.isCurrentRequest(first, anotherRequest))
        assertTrue(editor.isCurrentRequest(another.copy(), anotherRequest))
        val routes = listOf(first, anthropic, another)
        host.stack.addAll(listOf(AdvancedPageRoute, AiProvidersPageRoute))
        val drafts = routes.mapIndexed { index, route ->
            host.stack.add(route)
            val draft = editor.draftState(route) { AiProviderDraft.new(route.protocol) }
            assertEquals(route.protocol, draft.value.protocol)
            assertEquals("", draft.value.apiKey)
            assertEquals(AiProviderDraft.new(route.protocol).apiUrl, draft.value.apiUrl)
            draft.value = draft.value.copy(apiKey = "pending-$index", apiUrl = "https://provider-$index.example")
            draft
        }

        val before = activity.get()
        activity.recreate()
        assertNotSame(before, activity.get())
        val nextHost = ViewModelProvider(activity.get())[Host::class.java]
        val nextEditor = ViewModelProvider(activity.get())[AiProviderDetailViewModel::class.java]
        val created = mutableListOf<AiConfig>()
        for (index in routes.indices.reversed()) {
            val route = nextHost.stack.last() as AiProviderDetailRoute
            assertEquals(routes[index], route)
            val draft = nextEditor.draftState(route.copy()) { error("Draft should survive rotation") }
            assertSame(drafts[index], draft)
            assertEquals("pending-$index", draft.value.apiKey)
            assertEquals("https://provider-$index.example", draft.value.apiUrl)
            route.saveDraft(
                draft.value,
                replaceRoute = { nextHost.stack[nextHost.stack.lastIndex] = it },
                add = { config ->
                    created.add(config.copy(id = "saved-$index"))
                    created.last().id
                },
                mutate = { _, _ -> error("Each new editor must add its own provider") },
            )
            val saved = nextHost.stack.last() as AiProviderDetailRoute
            assertEquals("saved-$index", saved.id)
            assertEquals(routes[index].protocol, created.last().protocol)
            assertEquals("pending-$index", created.last().apiKey)
            assertEquals("https://provider-$index.example", created.last().apiUrl)
            val existing = nextEditor.draftState(saved) { AiProviderDraft.of(created.last()) }
            assertSame(existing, nextEditor.draftState(saved.copy(protocol = "other")) { error("Same provider ID") })
            nextEditor.discardNewDraft(route)
            assertEquals("", nextEditor.draftState(route) { AiProviderDraft.new(route.protocol) }.value.apiKey)
            nextHost.stack.removeAt(nextHost.stack.lastIndex)
        }
        assertEquals(3, created.size)
        activity.pause().stop().destroy()
    }

    @Test
    fun savedProviderIsEditedAfterActivityAndViewModelsAreRecreated() {
        val first = start()
        val host = ViewModelProvider(first.get())[Host::class.java]
        host.homeTab = 3
        val create = AiProviderDetailRoute(protocol = "anthropic")
        host.stack.addAll(listOf(AdvancedPageRoute, AiProvidersPageRoute, create))
        val rows = mutableListOf<AiConfig>()
        val configuredValue = "configured-test-value"
        val pendingValue = "unsaved-test-value"
        create.saveDraft(
            AiProviderDraft.new(create.protocol).copy(name = "original", apiKey = configuredValue),
            replaceRoute = { host.stack[host.stack.lastIndex] = it },
            add = { config ->
                rows.add(config.copy(id = "persisted-id"))
                rows.single().id
            },
            mutate = { _, _ -> error("Creating must insert") },
        )
        val saved = AiProviderDetailRoute(id = rows.single().id)
        assertEquals(saved, host.stack.last())
        val editor = ViewModelProvider(first.get())[AiProviderDetailViewModel::class.java]
        val draft = editor.draftState(saved) { AiProviderDraft.of(rows.single()) }
        draft.value = draft.value.copy(apiKey = pendingValue)

        val state = first.savedState { bytes ->
            for (charset in listOf(Charsets.UTF_8, Charsets.UTF_16LE)) {
                val contents = bytes.toString(charset)
                assertFalse(contents.contains(pendingValue))
                assertFalse(contents.contains(configuredValue))
            }
        }
        val next = start(state)
        val restored = ViewModelProvider(next.get())[Host::class.java]
        val restoredEditor = ViewModelProvider(next.get())[AiProviderDetailViewModel::class.java]
        assertNotSame(host, restored)
        assertNotSame(editor, restoredEditor)
        assertEquals(3, restored.homeTab)
        assertEquals(listOf(HomeRoute, AdvancedPageRoute, AiProvidersPageRoute, saved), restored.stack.toList())
        val route = restored.stack.last() as AiProviderDetailRoute
        val row = rows.single { it.id == route.id }
        val restoredDraft = restoredEditor.draftState(route) { AiProviderDraft.of(row) }.value
        assertEquals(configuredValue, restoredDraft.apiKey)
        route.saveDraft(
            restoredDraft.copy(name = "edited"),
            replaceRoute = { error("Saving an existing editor must keep its entry") },
            add = { error("Saving the restored editor must not create another provider") },
            expectedProvider = row,
            mutate = { id, edit ->
                val index = rows.indexOfFirst { it.id == id }
                val before = rows[index]
                val after = edit(before)
                rows[index] = after
                before to after
            },
        )
        assertEquals(row.copy(name = "edited"), rows.single())

        restored.stack.removeAt(restored.stack.lastIndex)
        assertEquals(AiProvidersPageRoute, restored.stack.last())
        val afterBack = start(next.savedState())
        assertFalse(ViewModelProvider(afterBack.get())[Host::class.java].stack.any { it is AiProviderDetailRoute })
        afterBack.pause().stop().destroy()
    }
}
