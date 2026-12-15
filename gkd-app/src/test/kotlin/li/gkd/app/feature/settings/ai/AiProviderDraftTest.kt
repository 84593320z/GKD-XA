package li.gkd.app.feature.settings.ai

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import li.gkd.app.data.settings.AiConfig
import li.gkd.app.data.settings.AiEndpointMode
import li.gkd.app.data.settings.AiHeader
import li.gkd.app.data.settings.AiModel
import li.gkd.app.data.settings.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AiProviderDraftTest {
    private val provider = AiConfig(
        id = "provider",
        name = "Provider",
        apiUrl = "https://a.example/v1",
        apiKey = "first",
        headers = listOf(AiHeader("X-Team", "a")),
    )
    private val remote = listOf(AiModel(modelId = "remote", displayName = "Remote"))

    @Test
    fun providerEditorUsesTheExactVisibleMutationResultAcrossSameIdReplacement() {
        val original = provider
        val replacement = provider.copy(apiUrl = "https://b.example", apiKey = "replacement")
        val draft = AiProviderDraft.of(original).copy(name = "Edited")
        var current = replacement

        val rejected = saveAiProviderDraft(original, draft) { _, transform ->
            val before = current
            val after = transform(before)
            current = after
            before to after
        }
        assertNull(rejected)
        assertEquals(replacement, current)

        // The provider can be restored again just after the write lock is released.
        current = original
        val saved = saveAiProviderDraft(original, draft) { _, transform ->
            val before = current
            val after = transform(before)
            current = replacement
            before to after
        }
        assertEquals("Edited", saved?.name)
        assertEquals(replacement, current)

        // The next edit uses the returned A snapshot and therefore cannot take over B.
        val staleSave = saveAiProviderDraft(
            checkNotNull(saved), AiProviderDraft.of(saved).copy(apiKey = "stale"),
        ) { _, transform ->
            val before = current
            val after = transform(before)
            current = after
            before to after
        }
        assertNull(staleSave)
        assertEquals(replacement, current)
    }

    @Test
    fun blockedWritesCannotReportProviderOrModelSuccessOrReplaceTheNewRoute() {
        val blocked: AiStoreMutation = { null }
        val mutate: AiProviderSnapshotMutation = { id, edit -> AiProviders.mutateWithSnapshots(id, edit, blocked) }
        val current = provider.copy(models = remote, model = remote.single().modelId)
        val draft = AiProviderDraft.of(current)
        assertNull(AiProviderDetailRoute().saveDraft(
            draft.copy(id = ""),
            replaceRoute = { error("Rejected create must retain the draft") },
            add = { AiProviders.add(it, blocked) },
            mutate = mutate,
        ))
        assertNull(saveAiProviderDraft(current, draft.copy(name = "Edited"), mutate))
        assertEquals(false, AiProviders.setActive(current, blocked))
        assertEquals(false, AiProviders.remove(current, blocked))
        assertEquals(false, selectAiModel(current, "remote", mutate))
        assertNull(deleteAiModels(current, setOf("remote"), mutate))
        assertEquals(AiModelSaveResult.Missing, saveAiModel(current, null, AiModel("new"), mutate))
        assertNull(saveFetchedAiModels(current, listOf(AiModel("new")), mutate))
        assertNull(draft.applyTestModels(
            current, current, remote,
            updateDraft = { error("Do not cache a rejected write on a saved target") },
            read = { current },
            save = { config, models -> saveFetchedAiModels(config, models, mutate) },
        ))
    }

    @Test
    fun confirmedRemovalNeverDeletesAReplacementWithTheSameId() {
        val replacement = provider.copy(apiUrl = "https://b.example", apiKey = "replacement")
        var current = SettingsStore(
            actionToast = "App",
            customNotifTitle = "App",
            updateChannel = 0,
            aiProviders = listOf(replacement),
        )

        val update: AiStoreMutation = { transform ->
            val before = current
            val after = transform(before)
            current = after
            before to after
        }

        assertEquals(false, AiProviders.remove(provider, update))
        assertEquals(false, AiProviders.setActive(provider, update))
        assertEquals("", current.aiActiveProviderId)
        assertNull(AiProviders.add(provider, update))
        assertEquals(listOf(replacement), current.aiProviders)
        assertEquals(true, AiProviders.setActive(replacement, update))
        assertEquals(replacement.id, current.aiActiveProviderId)
    }

    @Test
    fun fetchCompletingAfterDeleteOrRenameCannotRestoreRemovedModelIds() = runBlocking {
        val original = provider.copy(model = "a", models = listOf(AiModel("a"), AiModel("b")))
        var current = original
        val response = CompletableDeferred<List<AiModel>>()
        val fetch = async(start = CoroutineStart.UNDISPATCHED) {
            saveFetchedAiModels(original, response.await()) { _, edit ->
                val before = current
                val after = edit(before)
                current = after
                before to after
            }
        }
        val renamed = AiModel("renamed", "Manual", contextWindow = 8192, reasoning = false)
        assertEquals(AiModelSaveResult.Saved, saveAiModel(original, original.models.first(), renamed) { _, edit ->
            val before = current
            val after = edit(before)
            current = after
            before to after
        })
        assertEquals("renamed", current.model)
        assertEquals(1, deleteAiModels(original, setOf("b")) { _, edit ->
            val before = current
            val after = edit(before)
            current = after
            before to after
        })
        response.complete(original.models + AiModel("renamed", "Remote", contextWindow = 999, reasoning = true) + remote)
        assertEquals(1, fetch.await())
        assertEquals(listOf(renamed) + remote, current.models)
        assertEquals("renamed", current.model)
        assertEquals(1, deleteAiModels(current, setOf("renamed")) { _, edit ->
            val before = current
            val after = edit(before)
            current = after
            before to after
        })
        assertEquals("", current.model)
        assertEquals(remote, current.models)
    }

    @Test
    fun selectionRequiresBothTheRenderedTargetAndAnExistingModelId() {
        val rendered = provider.copy(models = remote)
        assertEquals("remote", rendered.selectModelIfCurrent(rendered, "remote").model)
        assertEquals(provider, provider.selectModelIfCurrent(rendered, "remote"))
        val removed = rendered.copy(models = emptyList())
        assertEquals(removed, removed.selectModelIfCurrent(rendered, "remote"))
        val restored = rendered.copy(apiUrl = "https://other.example")
        assertEquals(restored, restored.selectModelIfCurrent(rendered, "remote"))
    }

    @Test
    fun staleTestResultsCannotBeReattachedToADeletedOrReplacedProvider() {
        val draft = AiProviderDraft.of(provider)
        for (latest in listOf(null, provider.copy(apiKey = "changed"))) {
            assertNull(draft.applyTestModels(
                provider, provider, remote, updateDraft = { error("Obsolete draft write") },
                read = { latest }, save = { _, _ -> error("Obsolete provider write") },
            ))
        }
    }

    @Test
    fun confirmedBulkDeleteKeepsModelsFetchedWhileDialogWasOpen() = runBlocking {
        val original = provider.copy(model = "a", models = listOf(AiModel("a"), AiModel("keep"), AiModel("b")))
        var current = original
        val confirmation = CompletableDeferred<Boolean>()
        val staleProvider = original
        val delete = async(start = CoroutineStart.UNDISPATCHED) {
            val selectedIds = setOf("a", "b")
            if (confirmation.await()) {
                deleteAiModels(staleProvider, selectedIds) { id, transform ->
                    assertEquals(original.id, id)
                    val before = current
                    val after = transform(before)
                    current = after
                    before to after
                }
            }
        }
        val updated = AiModel("keep", "Fetched name")
        saveFetchedAiModels(original, remote + updated) { _, transform ->
            val before = current
            val after = transform(before)
            current = after
            before to after
        }
        val renamed = AiModel("renamed", "Renamed while confirming")
        assertEquals(AiModelSaveResult.Saved, saveAiModel(original, original.models.first(), renamed) { _, transform ->
            val before = current
            val after = transform(before)
            current = after
            before to after
        })
        current = current.copy(model = "remote", name = "Edited provider")
        confirmation.complete(true)
        delete.await()
        assertEquals(listOf(renamed, updated) + remote, current.models)
        assertEquals("remote", current.model)
        assertEquals("Edited provider", current.name)
    }

    @Test
    fun sameIdReplacementAndDuplicateConcurrentAddsAreReportedFromAtomicSnapshots() {
        val originalModel = AiModel("model")
        val original = provider.copy(model = "model", models = listOf(originalModel))
        val replacement = original.copy(apiUrl = "https://replacement.example", models = listOf(AiModel("replacement")))
        var current = replacement
        val saved = saveAiModel(original, originalModel, originalModel.copy(displayName = "Changed")) { _, transform ->
            val before = current
            val after = transform(before)
            current = after
            before to after
        }
        assertEquals(AiModelSaveResult.Missing, saved)
        assertNull(deleteAiModels(original, setOf("model")) { _, transform ->
            val before = current
            val after = transform(before)
            current = after
            before to after
        })
        assertNull(saveFetchedAiModels(original, remote) { _, transform ->
            val before = current
            val after = transform(before)
            current = after
            before to after
        })
        assertEquals(replacement, current)

        current = original.copy(models = emptyList())
        val added = AiModel("concurrent")
        fun mutate(transform: (AiConfig) -> AiConfig): Pair<AiConfig, AiConfig> {
            val before = current
            val after = transform(before)
            current = after
            return before to after
        }
        assertEquals(AiModelSaveResult.Saved, saveAiModel(original, null, added) { _, transform -> mutate(transform) })
        assertEquals(AiModelSaveResult.Duplicate, saveAiModel(original, null, added) { _, transform -> mutate(transform) })
        assertEquals(listOf(added), current.models)

        val legacyDuplicates = original.copy(models = listOf(AiModel("duplicate"), AiModel("duplicate")))
        current = legacyDuplicates
        assertEquals(2, deleteAiModels(legacyDuplicates, setOf("duplicate")) { _, transform -> mutate(transform) })
        assertEquals(emptyList<AiModel>(), current.models)
    }

    @Test
    fun dialogEditsKeepRefreshedFieldsAndRespectExplicitOverrides() {
        val initial = AiModel("m")
        val original = provider.copy(model = "m", models = listOf(initial))
        val refreshed = AiModel("m", "Remote name", contextWindow = 32768, reasoning = true)
        var current = original.copy(models = listOf(refreshed))
        val edited = initial.copy(displayName = "Manual name")
        val result = saveAiModel(original, initial, edited) { _, edit ->
            val before = current
            val after = edit(before)
            current = after
            before to after
        }
        assertEquals(AiModelSaveResult.Saved, result)
        assertEquals(refreshed.copy(displayName = "Manual name"), current.models.single())
        val override = initial.copy(contextWindow = 8192, reasoning = false)
        assertEquals(AiModelSaveResult.Saved, saveAiModel(current, initial, override) { _, edit ->
            val before = current
            val after = edit(before)
            current = after
            before to after
        })
        assertEquals(override.copy(displayName = "Manual name"), current.models.single())
    }

    @Test
    fun renameKeepsDefaultLabelAndCurrentSelectionInSync() {
        val initial = AiModel("m")
        var current = provider.copy(model = "m", models = listOf(initial))
        val result = saveAiModel(current, initial, initial.copy(modelId = "new")) { _, edit ->
            val before = current
            val after = edit(before)
            current = after
            before to after
        }
        assertEquals(AiModelSaveResult.Saved, result)
        assertEquals(AiModel("new"), current.currentModel())
    }

    @Test
    fun modelEditsAndSingleDeleteOnlyChangeTheirOwnIds() {
        val original = provider.copy(models = listOf(AiModel("edit"), AiModel("delete")))
        var current = original
        val renamed = AiModel("renamed", "User name")
        val added = AiModel("added")
        val other = AiModel("other")
        current = current.copy(models = current.models + remote)
        assertEquals(AiModelSaveResult.Saved, saveAiModel(original, original.models.first(), renamed) { _, edit ->
            val before = current
            val after = edit(before)
            current = after
            before to after
        })
        assertEquals(listOf(renamed, AiModel("delete")) + remote, current.models)
        current = current.copy(models = current.models + other)
        assertEquals(AiModelSaveResult.Saved, saveAiModel(original, null, added) { _, edit ->
            val before = current
            val after = edit(before)
            current = after
            before to after
        })
        assertEquals(1, deleteAiModels(original, setOf("delete")) { _, edit ->
            val before = current
            val after = edit(before)
            current = after
            before to after
        })
        assertEquals(listOf(renamed) + remote + other + added, current.models)
    }

    @Test
    fun editingCannotResurrectDeletedModelsOrOverwriteFetchedIds() {
        val original = provider.copy(models = listOf(AiModel("original")))
        var current = original
        val change = AiModel("remote", "Edited name")
        current = current.copy(models = current.models + remote)
        val renamed = saveAiModel(original, original.models.single(), change) { _, edit ->
            val before = current
            val after = edit(before)
            current = after
            before to after
        }
        assertEquals(AiModelSaveResult.Duplicate, renamed)
        assertEquals(original.models + remote, current.models)
        val added = saveAiModel(original, null, change) { _, edit ->
            val before = current
            val after = edit(before)
            current = after
            before to after
        }
        assertEquals(AiModelSaveResult.Duplicate, added)
        current = current.copy(models = remote)
        val missing = saveAiModel(original, original.models.single(), AiModel("updated")) { _, edit ->
            val before = current
            val after = edit(before)
            current = after
            before to after
        }
        assertEquals(AiModelSaveResult.Missing, missing)
        assertEquals(remote, current.models)
        val restored = original.copy(apiUrl = "https://restored.example")
        current = restored
        assertNull(deleteAiModels(original, setOf("original")) { _, edit ->
            val before = current
            val after = edit(before)
            assertEquals(before, after)
            current = after
            before to after
        })
    }

    @Test
    fun savingStaleDraftRetainsLatestModelAndDeletesOrRenamesHeaders() {
        val original = AiConfig(id = "provider", name = "Provider", model = "old", headers = listOf(
            AiHeader("X-Delete", "secret-a"), AiHeader("X-Old", "secret-b"),
        ))
        val draft = AiProviderDraft.of(original).copy(headers = listOf(
            AiHeaderDraft(name = "X-New", value = "replacement"),
        ))
        val models = listOf(AiModel(modelId = "new", displayName = "New"))
        val saved = draft.toProvider(original.copy(model = "new", models = models))
        assertEquals("new", saved.model)
        assertEquals(models, saved.models)
        assertEquals(listOf(AiHeader("X-New", "replacement")), saved.headers)
    }

    @Test
    fun emptyHeaderDraftClearsAllExistingHeaders() {
        val original = AiConfig(headers = listOf(AiHeader("Authorization", "secret")))
        assertEquals(emptyList<AiHeader>(), AiProviderDraft.of(original).copy(headers = emptyList()).toProvider(original).headers)
    }

    @Test
    fun fetchedModelsMergeIntoLatestUserEditedProvider() = runBlocking {
        val original = provider.copy(models = listOf(AiModel("removed", "Removed by user")))
        var saved = original
        var draft = AiProviderDraft.of(original)
        val request = draft.toProvider(original)
        val response = CompletableDeferred<List<AiModel>>()
        val test = async(start = CoroutineStart.UNDISPATCHED) {
            val models = response.await()
            draft.applyTestModels(request, original, models, updateDraft = { error("Already saved") }, read = { saved }) { config, result ->
                saveFetchedAiModels(config, result) { _, transform ->
                    val before = saved
                    val after = transform(before)
                    saved = after
                    before to after
                }
            }
        }
        val custom = AiModel("custom", "User label")
        saved = saved.copy(name = "Renamed", model = "custom", models = listOf(custom))
        draft = draft.copy(temperature = "") // In-progress unrelated edits need not parse as a number.
        response.complete(listOf(AiModel("custom", "Server label")) + remote)
        assertEquals(1, test.await())
        assertEquals("Renamed", saved.name)
        assertEquals("custom", saved.model)
        assertEquals(listOf(custom) + remote, saved.models)
    }

    @Test
    fun connectionTestIgnoresResultsForAnEditedDraftTarget() = runBlocking {
        val initial = AiProviderDraft.of(provider)
        for (edited in listOf(
            initial.copy(apiUrl = "https://b.example"),
            initial.copy(protocol = "anthropic"),
            initial.copy(endpointMode = AiEndpointMode.RESPONSES),
            initial.copy(apiKey = "second"),
            initial.copy(anthropicVersion = "another-version"),
            initial.copy(headers = listOf(AiHeaderDraft(name = "X-Team", value = "b"))),
        )) {
            var draft = initial
            val response = CompletableDeferred<List<AiModel>>()
            val test = async(start = CoroutineStart.UNDISPATCHED) {
                val request = draft.toProvider(provider)
                val models = response.await()
                draft.applyTestModels(request, provider, models, updateDraft = { error("Stale draft write") }) { _, _ ->
                    error("Stale provider write")
                }
            }
            draft = edited
            response.complete(remote)
            assertNull(test.await())
            assertEquals(emptyList<AiModel>(), draft.toProvider(provider).models)
        }
    }

    @Test
    fun newProviderModelsAreStagedUntilTheRealCreateRouteSaves() = runBlocking {
        val route = AiProviderDetailRoute()
        var draft = AiProviderDraft.of(provider.copy(id = ""))
        val response = CompletableDeferred<List<AiModel>>()
        val test = async(start = CoroutineStart.UNDISPATCHED) {
            val request = draft.toProvider(AiConfig())
            val models = response.await()
            draft.applyTestModels(request, null, models, updateDraft = { draft = it }) { _, _ ->
                error("No provider exists before Save")
            }
        }
        draft = draft.edit { it.copy(name = "Edited during test") }
        response.complete(remote)
        assertEquals(1, test.await())
        var saved: AiConfig? = null
        route.saveDraft(
            draft,
            replaceRoute = { assertEquals("created", it.id) },
            add = { config -> saved = config.copy(id = "created"); "created" },
            mutate = { _, _ -> error("Creating must add the provider") },
        )
        assertEquals("Edited during test", saved?.name)
        assertEquals(remote, saved?.models)
        val changed = draft.edit { it.copy(apiKey = "other-account") }
        assertEquals(emptyList<AiModel>(), changed.toProvider(AiConfig()).models)
    }

    @Test
    fun unsavedEndpointResultsStayInTheDraftUntilSaveAndPreserveLocalEdits() {
        var draft = AiProviderDraft.of(provider).edit { it.copy(apiUrl = "https://b.example") }
        val request = draft.toProvider(provider)
        val count = draft.applyTestModels(request, provider, remote, updateDraft = { draft = it }, read = { provider }) { _, _ ->
            error("Must not write the new endpoint's models into the old endpoint")
        }
        assertEquals(1, count)
        val local = AiModel("manual", "Added manually")
        val saved = draft.toProvider(provider.copy(model = "manual", models = listOf(local)))
        assertEquals("https://b.example", saved.apiUrl)
        assertEquals("manual", saved.model)
        assertEquals(listOf(local) + remote, saved.models)
    }

    @Test
    fun modelTabRejectsRestoredTargetsOnEverySettingsTransform() = runBlocking {
        val restored = provider.copy(apiUrl = "https://restored.example")
        var saved = provider
        val response = CompletableDeferred<List<AiModel>>()
        val fetch = async(start = CoroutineStart.UNDISPATCHED) {
            val request = saved
            saveFetchedAiModels(request, response.await()) { _, transform ->
                val before = saved
                val after = transform(before)
                saved = after
                before to after
            }
        }
        saved = restored
        response.complete(remote)
        assertNull(fetch.await())
        assertEquals(restored, saved)

        // Restore can also replace the provider between reading the store and taking its write lock.
        saved = restored
        val discarded = saveFetchedAiModels(provider, remote) { _, transform ->
            val before = saved
            val after = transform(before)
            saved = after
            before to after
        }
        assertNull(discarded)
        assertEquals(restored, saved)

        // Settings may evaluate the same transform again on a rollback copy with different credentials.
        saved = provider
        val rollback = provider.copy(apiKey = "second")
        val added = saveFetchedAiModels(provider, remote) { _, transform ->
            val before = saved
            val after = transform(before)
            assertEquals(rollback, transform(rollback))
            saved = after
            before to after
        }
        assertEquals(1, added)
        assertEquals(remote, saved.models)
    }
}
