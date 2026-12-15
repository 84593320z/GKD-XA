package li.gkd.app.data.settings

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import java.io.IOException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import li.gkd.app.util.json
import li.gkd.app.util.SnapshotDisplayModeOption
import li.gkd.db.PendingSettingsRestore
import org.junit.Test
import java.nio.file.Files

/** Unit tests exercise the production files and writer. Room transaction behavior has its own fixture. */
internal class TestRestoreDao : PendingSettingsRestore.RestoreDao {
    private var pending: PendingSettingsRestore? = null

    override suspend fun insert(restore: PendingSettingsRestore) {
        check(pending == null)
        pending = restore
    }

    override suspend fun pending() = pending

    override suspend fun finish(manifest: String): Int {
        if (pending?.manifest != manifest) return 0
        pending = null
        return 1
    }
}

internal suspend fun <T> SettingsRepository.withBackupRestore(
    entries: Map<String, String>,
    block: suspend () -> T,
): T = withBackupRestore(TestRestoreDao(), {}, { entries }) { record ->
    val result = block()
    record()
    result
}

class SettingsRepositoryTest {
    @Test
    fun legacyDefaultEncodedBlurMigratesToAutoAndFalseRemainsDisabled() {
        fun loadBlurSettings(storeJson: String?): SettingsStore {
            val directory = Files.createTempDirectory("gkd-blur-default-test").toFile()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                storeJson?.let { directory.resolve("store.json").writeText(it) }
                val repository = SettingsRepository(
                    directory,
                    scope,
                    { testDefaults().copy(enableMiuixBlur = false) },
                    ::emptySet,
                )
                return repository.settings.value
            } finally {
                scope.cancel()
                directory.deleteRecursively()
            }
        }

        val missing = loadBlurSettings(null)
        assertEquals(MiuixBlurPreference.AUTO, missing.miuixBlurPreference)
        assertFalse(missing.enableMiuixBlur)
        // Keep unrelated, application-backed defaults explicit in this JVM fixture.
        val current = json.encodeToJsonElement(SettingsStore.serializer(), testDefaults()).jsonObject
        val legacy = current - "miuixBlurPreference"
        val empty = loadBlurSettings(JsonObject(legacy - "enableMiuixBlur").toString())
        assertEquals(MiuixBlurPreference.AUTO, empty.miuixBlurPreference)
        assertFalse(empty.enableMiuixBlur)
        val legacyDefaults = JsonObject(legacy).toString()
        assertTrue("\"httpServerPort\"" in legacyDefaults)
        assertTrue("\"enableMiuixBlur\":true" in legacyDefaults)
        val legacyTrue = loadBlurSettings(legacyDefaults)
        assertEquals(MiuixBlurPreference.AUTO, legacyTrue.miuixBlurPreference)
        assertFalse(legacyTrue.enableMiuixBlur)
        val legacyFalse = loadBlurSettings(JsonObject(legacy + ("enableMiuixBlur" to JsonPrimitive(false))).toString())
        assertEquals(MiuixBlurPreference.DISABLED, legacyFalse.miuixBlurPreference)
        assertFalse(legacyFalse.enableMiuixBlur)
    }

    @Test
    fun automaticBlurModeSurvivesUnrelatedSavesAndExplicitOverridesPersist() = runBlocking {
        val directory = Files.createTempDirectory("gkd-blur-mode-test").toFile()
        val settingsFile = directory.resolve("store.json")
        val scopes = mutableListOf<CoroutineScope>()
        fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.Default).also(scopes::add)
        var defaultBlurEnabled = false
        fun repository() = SettingsRepository(
            directory,
            newScope(),
            { testDefaults().copy(enableMiuixBlur = defaultBlurEnabled) },
            ::emptySet,
        )
        suspend fun awaitFileContains(text: String) {
            withTimeout(5_000) {
                while (!settingsFile.isFile || text !in settingsFile.readText()) delay(10)
            }
        }
        try {
            val automatic = repository()
            assertEquals(MiuixBlurPreference.AUTO, automatic.settings.value.miuixBlurPreference)
            assertFalse(automatic.settings.value.enableMiuixBlur)
            automatic.updateSettings { it.copy(enableMatch = false) }
            awaitFileContains("AUTO")

            defaultBlurEnabled = true
            val afterRestart = repository()
            assertEquals(MiuixBlurPreference.AUTO, afterRestart.settings.value.miuixBlurPreference)
            assertTrue(afterRestart.settings.value.enableMiuixBlur)

            afterRestart.updateSettings { it.copy(enableMiuixBlur = false) }
            assertEquals(MiuixBlurPreference.DISABLED, afterRestart.settings.value.miuixBlurPreference)
            awaitFileContains("DISABLED")
            val disabledAfterRestart = repository()
            assertEquals(MiuixBlurPreference.DISABLED, disabledAfterRestart.settings.value.miuixBlurPreference)
            assertFalse(disabledAfterRestart.settings.value.enableMiuixBlur)

            disabledAfterRestart.updateSettings { it.copy(enableMiuixBlur = true) }
            assertEquals(MiuixBlurPreference.ENABLED, disabledAfterRestart.settings.value.miuixBlurPreference)
            awaitFileContains("ENABLED")
            defaultBlurEnabled = false
            val enabledAfterRestart = repository()
            assertEquals(MiuixBlurPreference.ENABLED, enabledAfterRestart.settings.value.miuixBlurPreference)
            assertTrue(enabledAfterRestart.settings.value.enableMiuixBlur)

            enabledAfterRestart.updateSettings { it.copy(miuixBlurPreference = MiuixBlurPreference.AUTO) }
            assertEquals(MiuixBlurPreference.AUTO, enabledAfterRestart.settings.value.miuixBlurPreference)
            assertFalse(enabledAfterRestart.settings.value.enableMiuixBlur)
            awaitFileContains("AUTO")
        } finally {
            scopes.forEach { it.cancel() }
            directory.deleteRecursively()
        }
    }

    @Test
    fun explicitUpdateChangesStateAndSurvivesRepositoryRecreation() = runBlocking {
        val directory = Files.createTempDirectory("gkd-settings-test").toFile()
        val writeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val readScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val repository = SettingsRepository(
                directory,
                writeScope,
                ::testDefaults,
                ::emptySet,
            )

            repository.updateSettings {
                it.copy(enableMatch = false, httpServerPort = 9123, snapshotDisplayMode = SnapshotDisplayModeOption.ByApp.value)
            }

            assertFalse(repository.settings.value.enableMatch)
            assertEquals(9123, repository.settings.value.httpServerPort)
            assertEquals(2, repository.settings.value.snapshotDisplayMode)
            withTimeout(5_000) {
                while (!directory.resolve("store.json").isFile) delay(10)
            }

            val recreated = SettingsRepository(
                directory,
                readScope,
                ::testDefaults,
                ::emptySet,
            )
            assertFalse(recreated.settings.value.enableMatch)
            assertEquals(9123, recreated.settings.value.httpServerPort)
            assertEquals(2, recreated.settings.value.snapshotDisplayMode)
        } finally {
            writeScope.cancel()
            readScope.cancel()
            directory.deleteRecursively()
        }
    }

    @Test
    fun concurrentUpdatesPersistTheLatestState() = runBlocking {
        val directory = Files.createTempDirectory("gkd-settings-concurrent-test").toFile()
        val writeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val repository = SettingsRepository(
                directory,
                writeScope,
                ::testDefaults,
                ::emptySet,
            )

            coroutineScope {
                List(200) {
                    async(Dispatchers.Default) { repository.incrementActionCount() }
                }.awaitAll()
            }

            assertEquals(200L, repository.actionCount.value)
            awaitFileText(directory.resolve("action_count.txt"), "200")
        } finally {
            writeScope.cancel()
            directory.deleteRecursively()
        }
    }

    @Test
    fun writerContinuesAfterOnePersistenceFailure() = runBlocking {
        val parent = Files.createTempDirectory("gkd-settings-recovery-test").toFile()
        val directory = parent.resolve("missing")
        val writeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val repository = SettingsRepository(
                directory,
                writeScope,
                ::testDefaults,
                ::emptySet,
            )

            repository.incrementActionCount()
            val failure = runCatching {
                withTimeout(5_000) {
                    repository.withBackupRestore(mapOf("action_count.txt" to "100")) { }
                }
            }.exceptionOrNull()
            assertTrue(failure is IOException)

            directory.mkdirs()
            repository.incrementActionCount()
            awaitFileText(directory.resolve("action_count.txt"), "2")
        } finally {
            writeScope.cancel()
            parent.deleteRecursively()
        }
    }

    @Test
    fun failedRestoreKeepsLaterEditsAndIncrementsWithoutKeepingImportedValues() = runBlocking {
        withRepository { repository, directory ->
            repository.updateSettings { it.copy(enableMatch = true, httpServerPort = 8000) }
            repository.incrementActionCount()
            repository.replaceBlockMatchAppList(setOf("local.app"))
            val entries = mapOf(
                "store.json" to json.encodeToString(testDefaults().copy(enableMatch = false, httpServerPort = 9000)),
                "action_count.txt" to "100",
                "block_match_app_list.txt" to "imported.app",
            )

            val failure = runCatching {
                repository.withBackupRestore(entries) {
                    assertEquals(1L, repository.actionCount.value)
                    assertTrue(repository.settings.value.enableMatch)
                    assertEquals("1", directory.resolve("action_count.txt").readText())
                    coroutineScope {
                        val settings = async(Dispatchers.Default) {
                            repository.updateSettings { it.copy(httpServerPort = 8123) }
                            repository.updateBlockMatchAppList { it + "later.app" }
                        }
                        val increments = List(20) {
                            async(Dispatchers.Default) { repository.incrementActionCount() }
                        }
                        settings.await()
                        increments.awaitAll()
                    }
                    throw IOException("database commit failed")
                }
            }.exceptionOrNull()

            assertTrue(failure is IOException)
            assertTrue(repository.settings.value.enableMatch)
            assertEquals(8123, repository.settings.value.httpServerPort)
            assertEquals(21L, repository.actionCount.value)
            assertEquals(setOf("local.app", "later.app"), repository.blockMatchAppList.value)
            assertEquals("21", directory.resolve("action_count.txt").readText())
            val persisted = json.decodeFromString<SettingsStore>(directory.resolve("store.json").readText())
            assertEquals(repository.settings.value, persisted)
        }
    }

    @Test
    fun successfulRestoreKeepsImportedValuesAndLaterCommands() = runBlocking {
        withRepository { repository, directory ->
            val result = repository.withBackupRestore(mapOf("action_count.txt" to "100")) {
                assertEquals(0L, repository.actionCount.value)
                assertFalse(directory.resolve("action_count.txt").exists())
                repository.incrementActionCount()
                assertEquals(1L, repository.actionCount.value)
                assertFalse(directory.resolve("action_count.txt").exists())
                "committed"
            }
            awaitFileText(directory.resolve("action_count.txt"), "101")

            assertEquals("committed", result)
            assertEquals(101L, repository.actionCount.value)
            assertEquals("101", directory.resolve("action_count.txt").readText())
            // The import shadow must be released after success so another restore can start.
            repository.withBackupRestore(mapOf("action_count.txt" to "200")) { }
            assertEquals(200L, repository.actionCount.value)
        }
    }

    @Test
    fun commitMergesConcurrentCommandsAndOnlyPublishesAfterTheDecision() = runBlocking {
        withRepository { repository, directory ->
            val dao = TestRestoreDao()
            val old = testDefaults().copy(enableMatch = true, httpServerPort = 8000)
            val imported = old.copy(enableMatch = false, httpServerPort = 9000)
            repository.updateSettings { old }
            repository.incrementActionCount()
            val entries = mapOf(
                "store.json" to json.encodeToString(imported),
                "action_count.txt" to "42",
                "block_match_app_list.txt" to "imported.app",
            )
            val result = repository.withBackupRestore(dao, {}, { entries }) { record ->
                record()
                coroutineScope {
                    val counts = List(20) { async(Dispatchers.Default) { repository.incrementActionCount() } }
                    val (visibleBefore, visibleAfter) = repository.updateSettingsWithSnapshots {
                        it.copy(httpServerPort = it.httpServerPort + 1)
                    }
                    assertEquals(old, visibleBefore)
                    assertEquals(old.copy(httpServerPort = 8001), visibleAfter)
                    repository.updateBlockMatchAppList { it + "later.app" }
                    counts.awaitAll()
                }
                assertEquals(old.copy(httpServerPort = 8001), repository.settings.value)
                assertEquals(21L, repository.actionCount.value)
                assertEquals(setOf("later.app"), repository.blockMatchAppList.value)
                assertEquals("1", directory.resolve("action_count.txt").readText())
                assertEquals(old, json.decodeFromString<SettingsStore>(directory.resolve("store.json").readText()))
                "committed"
            }
            assertEquals("committed", result)
            assertEquals(null, dao.pending())
            assertEquals(imported.copy(httpServerPort = 9001), repository.settings.value)
            assertEquals(62L, repository.actionCount.value)
            assertEquals(setOf("imported.app", "later.app"), repository.blockMatchAppList.value)
            entries.keys.forEach { name ->
                assertEquals(repository.exportBackupEntries().getValue(name), directory.resolve(name).readText())
            }
        }
    }

    @Test
    fun pendingSettingsImportRejectsAiEditsButMergesOtherCommandsOnCommitAndRollback() = runBlocking {
        for (commit in listOf(false, true)) {
            withRepository { repository, directory ->
                val visible = AiConfig(id = "same", apiUrl = "https://a.example")
                val incoming = visible.copy(apiUrl = "https://b.example")
                val old = testDefaults().copy(aiProviders = listOf(visible), httpServerPort = 8000)
                val imported = old.copy(aiProviders = listOf(incoming), httpServerPort = 9000)
                repository.updateSettings { old }
                val entries = mapOf("store.json" to json.encodeToString(imported), "action_count.txt" to "42")
                val result = runCatching {
                    repository.withBackupRestore(entries) {
                        coroutineScope {
                            val edit = async(Dispatchers.Default) {
                                repository.tryUpdateAiProviders { error("Must not evaluate either provider") }
                            }
                            val ordinary = repository.updateSettingsAndGet {
                                it.copy(httpServerPort = it.httpServerPort + 1)
                            }
                            assertEquals(old.copy(httpServerPort = 8001), ordinary)
                            assertEquals(ordinary, repository.settings.value)
                            assertEquals(1L, repository.incrementActionCount())
                            assertNull(edit.await())
                        }
                        if (!commit) throw IOException("rollback")
                    }
                }
                if (commit) result.getOrThrow() else assertEquals("rollback", result.exceptionOrNull()?.message)
                val expected = if (commit) imported.copy(httpServerPort = 9001) else old.copy(httpServerPort = 8001)
                assertEquals(expected, repository.settings.value)
                assertEquals(if (commit) 43L else 1L, repository.actionCount.value)
                assertEquals(expected, json.decodeFromString<SettingsStore>(directory.resolve("store.json").readText()))

                // An unrelated file restore must not block edits to the resolved settings store.
                repository.withBackupRestore(mapOf("action_count.txt" to "99")) {
                    val (before, after) = checkNotNull(repository.tryUpdateAiProviders {
                        it.copy(aiActiveProviderId = visible.id)
                    })
                    assertEquals(expected, before)
                    assertEquals(expected.copy(aiActiveProviderId = visible.id), after)
                }
            }
        }
    }

    @Test
    fun failedPostCommitSyncPreservesEvidenceAndBlocksWritersUntilReopen() = runBlocking {
        withRepository { repository, directory ->
            val dao = TestRestoreDao()
            val file = directory.resolve("action_count.txt")
            var committed = false
            val failure = runCatching {
                repository.withBackupRestore(dao, { path ->
                    if (path == directory && committed) throw IOException("publish sync failed")
                }, { mapOf(file.name to "42") }) { record ->
                    record()
                    committed = true
                }
            }.exceptionOrNull()
            assertEquals("publish sync failed", failure?.message)
            val marker = checkNotNull(dao.pending())
            assertEquals("42", file.readText())
            assertEquals(0L, repository.actionCount.value)
            assertTrue(runCatching { repository.exportBackupEntries() }.isFailure)
            assertTrue(runCatching { repository.incrementActionCount() }.isFailure)
            assertTrue(runCatching { repository.updateSettings { it.copy(enableMatch = false) } }.isFailure)
            assertNull(repository.tryUpdateAiProviders { error("Recovery is required") })
            var started = false
            assertTrue(runCatching {
                repository.withBackupRestore(dao, {}, { mapOf(file.name to "99") }) { started = true }
            }.isFailure)
            assertFalse(started)
            assertEquals(marker, dao.pending())
            assertTrue(directory.resolve(".settings-restore/manifest.json").isFile)
            SettingsRestoreJournal(directory, dao) {}.recover()
            assertEquals(null, dao.pending())
            assertEquals("42", file.readText())
        }
    }

    @Test
    fun orphanCleanupDoesNotReplayAndCleanupFailureDoesNotUndoSuccess() = runBlocking {
        withRepository { repository, directory ->
            val dao = TestRestoreDao()
            val journal = SettingsRestoreJournal(directory, dao) {}
            val file = directory.resolve("action_count.txt")
            val stage = directory.resolve(".settings-restore")
            journal.stage(mapOf(file.name to "33"))
            journal.recover()
            assertFalse(file.exists())
            assertFalse(stage.exists())
            var cleanupFailed = false
            val result = repository.withBackupRestore(dao, { path ->
                if (path == directory && !stage.exists()) {
                    cleanupFailed = true
                    throw IOException("cleanup sync failed")
                }
            }, { mapOf(file.name to "44") }) { record ->
                record()
                "committed"
            }
            assertTrue(cleanupFailed)
            assertEquals("committed", result)
            assertEquals(null, dao.pending())
            assertEquals(44L, repository.actionCount.value)
            assertEquals("44", file.readText())
        }
    }

    @Test
    fun missingOrCorruptStageNeverPublishesEvenOneValidFile() = runBlocking {
        withRepository { _, directory ->
            val dao = TestRestoreDao()
            val journal = SettingsRestoreJournal(directory, dao) {}
            val count = directory.resolve("action_count.txt").apply { writeText("7") }
            val list = directory.resolve("block_match_app_list.txt")
            val marker = journal.stage(linkedMapOf(count.name to "42", list.name to "private.app"))
            journal.record(marker)
            val stage = directory.resolve(".settings-restore")
            val source = stage.resolve("after-${list.name}")
            val manifest = stage.resolve("manifest.json")
            assertFalse(manifest.readText().contains("private.app"))
            source.writeText("different.app")
            assertTrue(runCatching { journal.recover() }.isFailure)
            assertEquals("7", count.readText())
            assertFalse(list.exists())
            assertEquals(marker, dao.pending())
            source.writeText("private.app")
            manifest.appendText(" ")
            assertTrue(runCatching { journal.recover() }.isFailure)
            assertEquals("7", count.readText())
            assertEquals(marker, dao.pending())
            assertTrue(stage.deleteRecursively())
            assertTrue(runCatching { journal.recover() }.isFailure)
            assertEquals(marker, dao.pending())
            assertEquals("7", count.readText())
        }
    }

    @Test
    fun cancelledRestorePersistsRollbackAndRetainsUpdatesMadeWhileSuspended() = runBlocking {
        withRepository { repository, directory ->
            repository.incrementActionCount()
            val entered = CompletableDeferred<Unit>()
            val restore = launch {
                repository.withBackupRestore(mapOf("action_count.txt" to "100")) {
                    entered.complete(Unit)
                    awaitCancellation()
                }
            }
            withTimeout(5_000) { entered.await() }
            repository.incrementActionCount()
            withTimeout(5_000) { restore.cancelAndJoin() }

            assertEquals(2L, repository.actionCount.value)
            assertEquals("2", directory.resolve("action_count.txt").readText())
        }
    }

    @Test
    fun failedRestoreWriteDoesNotStartDatabaseWorkAndWriterCanRecover() = runBlocking {
        withRepository { repository, directory ->
            // A directory at the target path makes the atomic file replacement fail.
            directory.resolve("action_count.txt").mkdir()
            var databaseWorkStarted = false
            val result = runCatching {
                withTimeout(5_000) {
                    repository.withBackupRestore(mapOf("action_count.txt" to "100")) {
                        databaseWorkStarted = true
                    }
                }
            }
            assertTrue(result.exceptionOrNull() is IOException)
            assertFalse(databaseWorkStarted)
            assertEquals(0L, repository.actionCount.value)

            directory.resolve("action_count.txt").delete()
            repository.incrementActionCount()
            awaitFileText(directory.resolve("action_count.txt"), "1")
        }
    }

    @Test
    fun invalidRestoreNeverArchivesOrReplacesHealthySettings() = runBlocking {
        withRepository { repository, directory ->
            repository.updateSettings { it.copy(httpServerPort = 8123) }
            val healthy = json.encodeToString(repository.settings.value)
            awaitFileText(directory.resolve("store.json"), healthy)
            val initialEntries = repository.exportBackupEntries()
            var databaseWorkStarted = false
            val badInputs = listOf(
                mapOf("store.json" to "{broken", "action_count.txt" to "100"),
                mapOf("store.json" to json.encodeToString(testDefaults()), "action_count.txt" to "not-a-count"),
                mapOf("action_count.txt" to "-1"),
                mapOf("block_match_app_list.txt" to "valid.app\ninvalid app"),
                mapOf("../action_count.txt" to "42"),
            )
            badInputs.forEach { entries ->
                val result = runCatching {
                    repository.withBackupRestore(entries) { databaseWorkStarted = true }
                }
                assertTrue(result.isFailure)
                assertFalse(databaseWorkStarted)
                assertEquals(initialEntries, repository.exportBackupEntries())
                assertEquals(healthy, directory.resolve("store.json").readText())
                assertTrue(directory.listFiles().orEmpty().none { it.name.contains(".corrupt") })
            }
        }
    }

    private suspend fun withRepository(block: suspend (SettingsRepository, java.io.File) -> Unit) {
        val directory = Files.createTempDirectory("gkd-settings-restore-test").toFile()
        val writer = SupervisorJob()
        try {
            val repository = SettingsRepository(
                directory, CoroutineScope(writer + Dispatchers.Default), ::testDefaults, ::emptySet,
            )
            withTimeout(10_000) { block(repository, directory) }
        } finally {
            writer.cancelAndJoin()
            directory.deleteRecursively()
        }
    }

    private suspend fun awaitFileText(file: java.io.File, expected: String) {
        withTimeout(5_000) {
            // Windows can deny opens briefly while the atomic replacement is in progress.
            while (true) {
                val actual = try { file.takeIf { it.isFile }?.readText() } catch (_: IOException) { null }
                if (actual == expected) break
                delay(10)
            }
        }
    }

    private fun testDefaults() = SettingsStore(
        actionToast = "GKD",
        customNotifTitle = "GKD",
        updateChannel = 0,
    )
}
