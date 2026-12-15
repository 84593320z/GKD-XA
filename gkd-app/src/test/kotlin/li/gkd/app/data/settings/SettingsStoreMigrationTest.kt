package li.gkd.app.data.settings

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import li.gkd.app.util.json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class SettingsStoreMigrationTest {
    @Test
    fun legacyProviderWithoutNameOrModelRemainsLocaleNeutral() {
        val migrated = AiConfig(apiUrl = "https://example.invalid/v1", apiKey = "secret")
            .toMigratedAiProvider()

        assertEquals("", migrated.name)
        assertEquals("", migrated.model)
        assertEquals(emptyList<AiModel>(), migrated.models)
    }

    @Test
    fun legacyProviderKeepsExplicitNameThenModelAsFallback() {
        val named = AiConfig(name = "Saved name", model = " model-id ", apiUrl = "https://example.invalid")
            .toMigratedAiProvider()
        val unnamed = AiConfig(model = " model-id ", apiUrl = "https://example.invalid")
            .toMigratedAiProvider()

        assertEquals("Saved name", named.name)
        assertEquals("model-id", named.model)
        assertEquals("model-id", unnamed.name)
        assertEquals("model-id", unnamed.model)
    }

    private fun defaults() = SettingsStore(actionToast = "GKD", customNotifTitle = "GKD", updateChannel = 0)

    @Test
    fun loadAndRestoreRepairDuplicateIdentitiesWithoutSwitchingTheActiveProvider() = runBlocking {
        val directory = Files.createTempDirectory("gkd-ai-settings").toFile()
        val writer = SupervisorJob()
        try {
            val selected = AiConfig(id = "same", name = "Chosen", model = "m", models = listOf(
                AiModel("m", "Custom", 8192, true), AiModel("m"), AiModel(" "), AiModel("n"),
            ))
            val input = defaults().copy(aiActiveProviderId = "same", aiProviders = listOf(
                AiConfig(id = "same", enabled = false), AiConfig(id = "other"), selected, AiConfig(),
            ))
            val text = json.encodeToString(input)
            directory.resolve("store.json").writeText(text)
            val repo = SettingsRepository(directory, CoroutineScope(writer + Dispatchers.IO), ::defaults, ::emptySet)
            val loaded = repo.settings.value
            val providers = loaded.aiProviders
            assertEquals(4, providers.size)
            assertEquals(4, providers.map { it.id }.distinct().size)
            assertTrue(providers.all { it.id.isNotBlank() })
            assertEquals("same", providers.first().id)
            assertEquals(providers[2], loaded.activeAiProvider())
            assertEquals(listOf(AiModel("m", "Custom", 8192, true), AiModel("n")), providers[2].models)
            assertSame(loaded, loaded.migrateAiProviders())
            repo.updateSettings { it.copy(aiProviders = emptyList()) }
            repo.withBackupRestore(mapOf("store.json" to text)) { }
            assertEquals(loaded, repo.settings.value)
        } finally {
            writer.cancelAndJoin()
            directory.deleteRecursively()
        }
    }
}
