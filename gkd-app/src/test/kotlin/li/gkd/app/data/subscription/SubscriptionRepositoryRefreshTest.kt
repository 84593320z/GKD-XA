package li.gkd.app.data.subscription

import android.app.Application
import android.content.ContextWrapper
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import li.gkd.app.App
import li.gkd.app.data.RawSubscription
import li.gkd.app.launchIntentFailureMessage
import li.gkd.app.text.UiStrings
import li.gkd.app.ui.home.SubsManageUiState
import li.gkd.app.ui.share.isUiPermissionFailure
import li.gkd.app.ui.share.message
import li.gkd.app.ui.share.safeUiErrorMessage
import li.gkd.app.util.FolderUtils
import li.gkd.app.util.json
import li.gkd.db.Db
import li.gkd.db.LOCAL_SUBS_ID
import li.gkd.db.SubsItem
import li.gkd.db.initialize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentLinkedQueue

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = Application::class,
    shadows = [SubscriptionRefreshDirectorySyncShadow::class],
)
class SubscriptionRepositoryRefreshTest {
    // Db.initialize is once per process. Give each Room fixture a distinct Robolectric sandbox.
    @Test
    @Config(instrumentedPackages = ["li.gkd.app.testisolated.refresh.legacybak"])
    fun legacyLocalBackupLoadsAcrossRepeatedStartupWithoutBeingReplaced() = runBlocking {
        initializeStorage("legacy-bak-test.db")
        val archived = RawSubscription(LOCAL_SUBS_ID, "Recovered local", 7)
        val backup = FolderUtils.subsFolder.resolve("$LOCAL_SUBS_ID.json.bak")
        val encoded = json.encodeToString(archived)
        backup.writeText(encoded)

        // Production startup recovers an active journal before repository bodies are read.
        SubscriptionPersistence.recoverInterruptedMutation()
        SubscriptionRepository.initialize()
        assertEquals(LOCAL_SUBS_ID to ("Recovered local" to 7), localBodyIdentity())
        assertTrue(Db.subsItemDao.queryAll().any { it.id == LOCAL_SUBS_ID })
        assertEquals(encoded, backup.readText())
        assertFalse(FolderUtils.subsFolder.resolve("$LOCAL_SUBS_ID.json").exists())

        // A second process-style repository initialization remains on the same durable backup.
        SubscriptionRepository.initialize()
        assertEquals(LOCAL_SUBS_ID to ("Recovered local" to 7), localBodyIdentity())
        assertEquals(encoded, backup.readText())
        assertFalse(FolderUtils.subsFolder.resolve("$LOCAL_SUBS_ID.json").exists())
    }

    @Test
    @Config(instrumentedPackages = ["li.gkd.app.testisolated.refresh.journalbeforebak"])
    fun startupJournalRecoveryRunsBeforeLegacyBackupFallback() = runBlocking {
        initializeStorage("journal-before-bak-test.db")
        val oldBody = RawSubscription(LOCAL_SUBS_ID, "Committed old body", 4)
        val item = SubsItem(id = LOCAL_SUBS_ID, mtime = 11, order = 0)
        Db.subsItemDao.upsert(item)
        val backup = FolderUtils.subsFolder.resolve("$LOCAL_SUBS_ID.json.bak")
        val encoded = json.encodeToString(oldBody)
        backup.writeText(encoded)

        // Simulate a process death after publishing the candidate but before Room committed it.
        SubscriptionFileMutationJournal(FolderUtils.subsFolder) {}.stageAndInstall(
            listOf(SubscriptionBodyChange(LOCAL_SUBS_ID, 11, 12, RawSubscription(LOCAL_SUBS_ID, "Uncommitted", 5))),
        )
        assertTrue(FolderUtils.subsFolder.resolve("$LOCAL_SUBS_ID.json").isFile)
        assertFalse(backup.exists())

        // The production startup recovery sees Room's old mtime, restores .bak, then repository load reads it.
        SubscriptionPersistence.recoverInterruptedMutation()
        assertEquals(encoded, backup.readText())
        assertFalse(FolderUtils.subsFolder.resolve("$LOCAL_SUBS_ID.json").exists())
        SubscriptionRepository.initialize()
        assertEquals("Committed old body" to 4, SubscriptionRepository.awaitSnapshot()
            .subscriptions.getValue(LOCAL_SUBS_ID).let { it.name to it.version })
    }

    @Test
    @Config(instrumentedPackages = ["li.gkd.app.testisolated.refresh.primarywins"])
    fun primaryBodyWinsOverLegacyBackup() = runBlocking {
        initializeStorage("primary-wins-test.db")
        val primary = RawSubscription(LOCAL_SUBS_ID, "Primary", 3)
        val backup = RawSubscription(LOCAL_SUBS_ID, "Older backup", 2)
        FolderUtils.subsFolder.resolve("$LOCAL_SUBS_ID.json").writeText(json.encodeToString(primary))
        val backupFile = FolderUtils.subsFolder.resolve("$LOCAL_SUBS_ID.json.bak")
        val encodedBackup = json.encodeToString(backup)
        backupFile.writeText(encodedBackup)

        SubscriptionPersistence.recoverInterruptedMutation()
        assertEquals("Primary" to 3, SubscriptionFileStore.load(LOCAL_SUBS_ID).let { it.name to it.version })
        assertTrue(SubscriptionFileStore.hasBody(LOCAL_SUBS_ID))
        assertEquals(encodedBackup, backupFile.readText())
    }

    @Test
    @Config(instrumentedPackages = ["li.gkd.app.testisolated.refresh.badbak"])
    fun malformedAndWrongIdLegacyBackupsRemainVisibleAsLoadErrors() = runBlocking {
        initializeStorage("bad-bak-test.db")
        val malformedId = 91L
        val mismatchedId = 92L
        Db.subsItemDao.upsert(
            SubsItem(id = malformedId, order = 1),
            SubsItem(id = mismatchedId, order = 2),
        )
        val malformed = FolderUtils.subsFolder.resolve("$malformedId.json.bak").apply { writeText("not-json") }
        val wrongIdContent = json.encodeToString(RawSubscription(mismatchedId + 100, "Wrong id", 1))
        val wrongId = FolderUtils.subsFolder.resolve("$mismatchedId.json.bak").apply { writeText(wrongIdContent) }
        val localWrongIdContent = json.encodeToString(RawSubscription(993, "Wrong local id", 1))
        val localWrongId = FolderUtils.subsFolder.resolve("$LOCAL_SUBS_ID.json.bak").apply {
            writeText(localWrongIdContent)
        }

        SubscriptionPersistence.recoverInterruptedMutation()
        SubscriptionRepository.initialize()
        val snapshot = SubscriptionRepository.awaitSnapshot()
        assertTrue(snapshot.loadErrors.keys.containsAll(setOf(malformedId, mismatchedId, LOCAL_SUBS_ID)))
        assertEquals("not-json", malformed.readText())
        assertEquals(wrongIdContent, wrongId.readText())
        assertEquals(localWrongIdContent, localWrongId.readText())
        assertFalse(FolderUtils.subsFolder.resolve("$malformedId.json").exists())
        assertFalse(FolderUtils.subsFolder.resolve("$mismatchedId.json").exists())
        assertFalse(FolderUtils.subsFolder.resolve("$LOCAL_SUBS_ID.json").exists())
    }

    @Test
    fun androidPermissionErrorsUseErrnoNotTheOperationOrMessage() {
        for (code in listOf(OsConstants.EACCES, OsConstants.EPERM)) {
            val native = ErrnoException("open", code)
            val wrapped = IOException("/private/subscription.json", native)
            assertTrue(isUiPermissionFailure(native))
            assertEquals(UiStrings.launch_intent_permission_denied, launchIntentFailureMessage(wrapped))
            assertEquals(UiStrings.exception_permission_denied, safeUiErrorMessage(wrapped))
            val safe = sanitizeSubscriptionError(wrapped)
            assertTrue(safe is SecurityException)
            assertEquals(UiStrings.exception_permission_denied, safe.message)
            assertTrue(safe.cause == null)
        }
        val io = IOException("EACCES", ErrnoException("fsync", OsConstants.EIO))
        assertFalse(isUiPermissionFailure(io))
        assertFalse(sanitizeSubscriptionError(io) is SecurityException)
        assertEquals(UiStrings.exception_io_failure, safeUiErrorMessage(io))
    }

    @Test
    @Config(instrumentedPackages = ["li.gkd.app.testisolated.refresh.localdenied"])
    fun localCreationDeniedKeepsOtherRowsAndRetryClearsTheInlineError() = runBlocking {
        initializeStorage("local-denied.db")
        val remote = SubsItem(id = 96L, order = 1)
        Db.subsItemDao.upsert(remote)
        FolderUtils.subsFolder.resolve("96.json").writeText(body(96L, "Existing", 1))
        SubscriptionPersistence.recoverInterruptedMutation()
        SubscriptionRefreshDirectorySyncShadow.denyStaging = true
        val error = try {
            runCatching { SubscriptionRepository.initialize() }.exceptionOrNull()
        } finally {
            SubscriptionRefreshDirectorySyncShadow.denyStaging = false
        }
        assertTrue(error is SecurityException)
        val rows = Db.subsItemDao.queryAll()
        assertEquals(listOf(remote), rows)
        val snapshot = SubscriptionRepository.awaitSnapshot()
        assertEquals("Existing", snapshot.subscriptions.getValue(remote.id).name)
        val state = SubsManageUiState(rows, snapshot.subscriptions, false, snapshot.loadErrors, snapshot.updateErrors)
        // Coroutine stack recovery may copy the exception crossing the IO dispatcher.
        assertTrue(state.localCreationError is SecurityException)
        assertSame(snapshot.updateErrors.getValue(LOCAL_SUBS_ID), state.localCreationError)
        assertEquals(error?.message, state.localCreationError?.message)
        assertTrue(state.localCreationError?.cause == null)
        assertEquals(UiStrings.exception_permission_denied, state.localCreationError?.message)
        assertFalse(state.localCreationError.toString().contains(".preparing"))
        assertFalse(FolderUtils.subsFolder.resolve("$LOCAL_SUBS_ID.json").exists())

        SubscriptionRepository.ensureLocalSubscription()
        val saved = SubscriptionRepository.awaitSnapshot()
        assertTrue(saved.updateErrors.isEmpty())
        assertTrue(state.copy(subscriptions = saved.subscriptions, refreshErrors = saved.updateErrors).localCreationError == null)
        assertEquals(setOf(LOCAL_SUBS_ID, remote.id), saved.subscriptions.keys)
        assertTrue(FolderUtils.subsFolder.resolve("$LOCAL_SUBS_ID.json").isFile)
        val after = Db.subsItemDao.queryAll()
        SubscriptionRepository.ensureLocalSubscription()
        assertEquals(after, Db.subsItemDao.queryAll())
    }

    @Test
    @Config(instrumentedPackages = ["li.gkd.app.testisolated.refresh.newonly"])
    fun newSidecarIsNotPromotedWhenCreatingLocalSubscription() = runBlocking {
        initializeStorage("new-only-test.db")
        val pending = RawSubscription(LOCAL_SUBS_ID, "Uncommitted new file", 99)
        val newFile = FolderUtils.subsFolder.resolve("$LOCAL_SUBS_ID.json.new")
        newFile.writeText(json.encodeToString(pending))

        SubscriptionPersistence.recoverInterruptedMutation()
        SubscriptionRepository.initialize()

        val restored = SubscriptionRepository.awaitSnapshot().subscriptions.getValue(LOCAL_SUBS_ID)
        assertEquals(UiStrings.subscription_local to 0, restored.name to restored.version)
        assertTrue(FolderUtils.subsFolder.resolve("$LOCAL_SUBS_ID.json").isFile)
        assertFalse(newFile.exists()) // Successful first save retires the untrusted temporary suffix.
    }

    @Test
    @Config(instrumentedPackages = ["li.gkd.app.testisolated.refresh.explicitdelete"])
    fun explicitDeleteRemovesMainAndBothSidecarsForTheSelectedRow() = runBlocking {
        initializeStorage("explicit-delete-test.db")
        val id = 93L
        Db.subsItemDao.upsert(
            SubsItem(id = LOCAL_SUBS_ID, order = 0),
            SubsItem(id = id, order = 1),
        )
        val main = FolderUtils.subsFolder.resolve("$id.json").apply {
            writeText(json.encodeToString(RawSubscription(id, "Selected", 1)))
        }
        val backup = FolderUtils.subsFolder.resolve("$id.json.bak").apply { writeText("stale legacy backup") }
        val temporary = FolderUtils.subsFolder.resolve("$id.json.new").apply { writeText("uncommitted temporary") }
        SubscriptionPersistence.recoverInterruptedMutation()
        SubscriptionRepository.initialize()

        assertEquals(
            SubscriptionResult.Success(SubscriptionResult.SuccessKind.Deleted, count = 1),
            SubscriptionRepository.delete(id),
        )
        assertFalse(Db.subsItemDao.queryAll().any { it.id == id })
        assertFalse(main.exists())
        assertFalse(backup.exists())
        assertFalse(temporary.exists())
    }

    @Test
    @Config(instrumentedPackages = ["li.gkd.app.testisolated.refresh.concurrent"])
    fun writesCompleteDuringRefreshAndStaleDownloadsAreDiscarded() = runBlocking {
        val deletedId = 101L
        val disabledId = 102L
        val editedId = 103L
        val unchangedId = 104L
        val ids = setOf(deletedId, disabledId, editedId, unchangedId)
        initializeRepository(ids)

        val requested = Channel<Long>(Channel.UNLIMITED)
        val sendResponses = CompletableDeferred<Unit>()
        HttpClient(MockEngine { request ->
            val id = request.url.encodedPath.substringAfterLast('/').toLong()
            requested.send(id)
            sendResponses.await()
            respond(body(id, "Downloaded", 2))
        }).use { client ->
            withTimeout(20_000) {
                val refresh = async { SubscriptionRepository.refresh { client } }
                try {
                    // All four downloads must start before any response is available.
                    assertEquals(ids, List(ids.size) { requested.receive() }.toSet())
                    assertFalse(SubscriptionRepository.updating.value)
                    assertSame(SubscriptionResult.Busy, SubscriptionRepository.refresh { client })

                    assertEquals(
                        SubscriptionResult.Success(SubscriptionResult.SuccessKind.Deleted, count = 1),
                        SubscriptionRepository.delete(deletedId),
                    )
                    assertEquals(1, Db.subsItemDao.updateEnable(disabledId, false))
                    assertTrue(SubscriptionRepository.update(editedId) { it.copy(name = "Edited") })
                    assertFalse(refresh.isCompleted)
                } finally {
                    sendResponses.complete(Unit)
                }

                assertEquals(
                    SubscriptionResult.Success(SubscriptionResult.SuccessKind.Refreshed, count = 1),
                    refresh.await(),
                )
            }
        }

        val rowsById = Db.subsItemDao.queryAll().associateBy { it.id }
        assertEquals(setOf(LOCAL_SUBS_ID, disabledId, editedId, unchangedId), rowsById.keys)
        assertFalse(rowsById.getValue(disabledId).enable)
        assertFalse(FolderUtils.subsFolder.resolve("$deletedId.json").exists())
        val snapshot = SubscriptionRepository.awaitSnapshot()
        assertFalse(deletedId in snapshot.subscriptions)
        val expectedBodies = mapOf(
            disabledId to ("Original" to 1),
            editedId to ("Edited" to 1),
            unchangedId to ("Downloaded" to 2),
        )
        for ((id, expected) in expectedBodies) {
            assertEquals(expected, snapshot.subscriptions.getValue(id).let { it.name to it.version })
            assertEquals(expected, SubscriptionFileStore.load(id).let { it.name to it.version })
        }
        assertTrue(snapshot.updateErrors.isEmpty())
    }

    @Test
    @Config(instrumentedPackages = ["li.gkd.app.testisolated.refresh.linkedit"])
    fun linkEditCanFinishDuringRefreshAndOldResponseCannotReplaceIt() = runBlocking {
        val id = 171L
        initializeRepository(setOf(id))
        val old = Db.subsItemDao.queryAll().single { it.id == id }
        val newUrl = "https://refresh.example/new"
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        HttpClient(MockEngine { request ->
            if (request.url.encodedPath == "/new") respond(body(id, "Edited", 2)) else {
                started.complete(Unit)
                release.await()
                respond(body(id, "Outdated", 5))
            }
        }).use { client ->
            withTimeout(20_000) {
                val pending = async { SubscriptionRepository.refresh { client } }
                try {
                    started.await()
                    assertFalse(SubscriptionRepository.updating.value)
                    val stages = mutableListOf<SubscriptionAddStage>()
                    val result = SubscriptionRepository.addOrModifyRemote(newUrl, old, { client }) { stages += it }
                    assertEquals(SubscriptionResult.Success(SubscriptionResult.SuccessKind.Modified), result)
                    assertEquals(SubscriptionAddStage.entries.toList(), stages)
                    assertFalse(pending.isCompleted)
                } finally {
                    release.complete(Unit)
                }
                assertEquals(SubscriptionResult.Success(SubscriptionResult.SuccessKind.Refreshed), pending.await())
            }
        }
        assertEquals(newUrl, Db.subsItemDao.queryAll().single { it.id == id }.updateUrl)
        assertEquals("Edited", SubscriptionFileStore.load(id).name)
        assertEquals("Edited", SubscriptionRepository.awaitSnapshot().subscriptions.getValue(id).name)
        assertFalse(SubscriptionRepository.isBusy)
    }

    @Test
    @Config(instrumentedPackages = ["li.gkd.app.testisolated.refresh.linkrace"])
    fun delayedLinkEditRechecksIdentityAndNeverRecreatesDeletedRows() = runBlocking {
        initializeRepository(setOf(172L, 173L))
        for (id in listOf(172L, 173L)) {
            val old = Db.subsItemDao.queryAll().single { it.id == id }
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            HttpClient(MockEngine {
                started.complete(Unit)
                release.await()
                respond(body(id, "Stale", 9))
            }).use { client ->
                withTimeout(20_000) {
                    val pending = async {
                        SubscriptionRepository.addOrModifyRemote("https://refresh.example/new", old, { client }) {}
                    }
                    try {
                        started.await()
                        assertFalse(SubscriptionRepository.updating.value)
                        assertSame(SubscriptionResult.Busy, SubscriptionRepository.addOrModifyRemote(
                            "https://refresh.example/other", old, { client }) {})
                        if (id == 172L) {
                            assertTrue(SubscriptionRepository.update(id) { it.copy(name = "Saved", version = 3) })
                        } else {
                            assertTrue(SubscriptionRepository.delete(id) is SubscriptionResult.Success)
                        }
                    } finally {
                        release.complete(Unit)
                    }
                    assertEquals(UiStrings.subscription_content_conflict, pending.await().message)
                }
            }
        }
        val rows = Db.subsItemDao.queryAll().associateBy { it.id }
        assertEquals("https://refresh.example/172", rows.getValue(172L).updateUrl)
        assertEquals("Saved", SubscriptionFileStore.load(172L).name)
        assertFalse(173L in rows)
        assertFalse(SubscriptionFileStore.hasBody(173L))
        assertTrue(SubscriptionRepository.awaitSnapshot().updateErrors.isEmpty())
        assertFalse(SubscriptionRepository.isBusy)
    }

    @Test
    @Config(instrumentedPackages = ["li.gkd.app.testisolated.refresh.check"])
    fun quickCheckFallsBackOnBadResponsesButNotOnConnectionFailuresOrUnchangedVersions() = runBlocking {
        val ids = setOf(201L, 202L, 203L, 204L, 205L, 206L)
        initializeRepository(ids, quickCheck = true)
        val requested = ConcurrentLinkedQueue<String>()
        HttpClient(MockEngine { request ->
            val path = request.url.encodedPath
            requested.add(path)
            when (path) {
                "/check/201" -> respond("missing", HttpStatusCode.NotFound)
                "/check/202" -> respond("bad JSON")
                "/check/203" -> respond("x".repeat(64 * 1024 + 1))
                "/check/204" -> throw IOException("wrapped failure", ConnectException("private host"))
                "/check/205" -> throw SocketTimeoutException("private timeout")
                "/check/206" -> respond("""{"id":206,"version":1}""")
                else -> respond(body(path.removePrefix("/").toLong(), "Downloaded", 2))
            }
        }).use { client ->
            assertEquals(
                SubscriptionResult.Success(SubscriptionResult.SuccessKind.Refreshed, count = 3, failedCount = 2),
                SubscriptionRepository.refresh { client },
            )
        }
        assertEquals((ids.map { "/check/$it" } + listOf("/201", "/202", "/203")).sorted(), requested.sorted())
        val snapshot = SubscriptionRepository.awaitSnapshot()
        assertEquals(setOf(204L, 205L), snapshot.updateErrors.keys)
        for (id in ids) {
            val version = if (id <= 203L) 2 else 1
            assertEquals(version, snapshot.subscriptions.getValue(id).version)
            assertEquals(version, SubscriptionFileStore.load(id).version)
        }
    }

    @Test
    @Config(instrumentedPackages = ["li.gkd.app.testisolated.refresh.save"])
    fun failedSaveRollsBackOnlyThatItemAndLaterItemsStillCommit() = runBlocking {
        val failedId = 301L
        val savedId = 302L
        initializeRepository(setOf(failedId, savedId))
        val before = Db.subsItemDao.queryAll().associateBy { it.id }
        // A directory is not a valid legacy sidecar. The real journal will reject only this item.
        assertTrue(FolderUtils.subsFolder.resolve("$failedId.json.bak").mkdir())
        HttpClient(MockEngine { request ->
            respond(body(request.url.encodedPath.removePrefix("/").toLong(), "Downloaded", 2))
        }).use { client ->
            assertEquals(
                SubscriptionResult.Success(SubscriptionResult.SuccessKind.Refreshed, count = 1, failedCount = 1),
                SubscriptionRepository.refresh { client },
            )
        }
        val after = Db.subsItemDao.queryAll().associateBy { it.id }
        assertEquals(before.getValue(failedId), after.getValue(failedId))
        assertTrue(after.getValue(savedId).mtime > before.getValue(savedId).mtime)
        val snapshot = SubscriptionRepository.awaitSnapshot()
        assertEquals(setOf(failedId), snapshot.updateErrors.keys)
        assertFalse(snapshot.updateErrors.getValue(failedId).message.orEmpty().contains(".json.bak"))
        for ((id, version) in mapOf(failedId to 1, savedId to 2)) {
            assertEquals(version, snapshot.subscriptions.getValue(id).version)
            assertEquals(version, SubscriptionFileStore.load(id).version)
        }
        assertFalse(SubscriptionRepository.isBusy)
    }

    @Test
    @Config(instrumentedPackages = ["li.gkd.app.testisolated.refresh.cancel"])
    fun cancelledQuickCheckPropagatesWithoutFallbackAndReleasesRefreshGate() = runBlocking {
        val id = 401L
        initializeRepository(setOf(id), quickCheck = true)
        val requested = mutableListOf<String>()
        HttpClient(MockEngine { request ->
            requested.add(request.url.encodedPath)
            if (requested.size == 1) throw CancellationException("cancel check")
            respond(body(id, "Downloaded", 2))
        }).use { client ->
            try {
                SubscriptionRepository.refresh { client }
                fail("Quick-check cancellation was swallowed")
            } catch (_: CancellationException) {
                // Cancellation must propagate instead of turning into a per-item failure.
            }
            assertEquals(listOf("/check/$id"), requested)
            assertFalse(SubscriptionRepository.isBusy)
            assertTrue(SubscriptionRepository.awaitSnapshot().updateErrors.isEmpty())
            assertEquals(
                SubscriptionResult.Success(SubscriptionResult.SuccessKind.Refreshed, count = 1),
                SubscriptionRepository.refresh { client },
            )
            assertEquals(listOf("/check/$id", "/check/$id", "/$id"), requested)
        }
    }

    private suspend fun initializeRepository(ids: Set<Long>, quickCheck: Boolean = false) {
        initializeStorage("refresh-test.db")
        val items = ids.mapIndexed { order, id ->
            SubsItem(id = id, enable = true, order = order, updateUrl = "https://refresh.example/$id")
        }
        Db.subsItemDao.upsert(SubsItem(id = LOCAL_SUBS_ID, order = -1), *items.toTypedArray())
        for (id in ids) {
            val original = if (quickCheck) {
                """{"id":$id,"name":"Original","version":1,"checkUpdateUrl":"/check/$id"}"""
            } else body(id, "Original", 1)
            FolderUtils.subsFolder.resolve("$id.json").writeText(original)
        }
        SubscriptionPersistence.recoverInterruptedMutation()
        SubscriptionRepository.initialize()
    }

    private suspend fun initializeStorage(databaseName: String) {
        val context = RuntimeEnvironment.getApplication()
        // Give the production logger its App context without starting unrelated runtime services.
        ContextWrapper::class.java.getDeclaredField("mBase").apply { isAccessible = true }
            .set(App(), context.baseContext)
        ReflectionHelpers.setStaticField(FolderUtils::class.java, "storageRoot", context.filesDir)
        Db.initialize(context, FolderUtils.dbFolder.resolve(databaseName).absolutePath)
    }

    private suspend fun localBodyIdentity(): Pair<Long, Pair<String, Int>> =
        LOCAL_SUBS_ID to SubscriptionRepository.awaitSnapshot().subscriptions.getValue(LOCAL_SUBS_ID).let {
            it.name to it.version
        }

    private fun body(id: Long, name: String, version: Int): String =
        """{"id":$id,"name":"$name","version":$version}"""
}

/** Robolectric cannot open directories for fsync. Keep the journal's file and Room operations real. */
@Implements(Os::class)
class SubscriptionRefreshDirectorySyncShadow {
    companion object {
        private val directoryFd = FileDescriptor()
        @Volatile var denyStaging = false

        @JvmStatic
        @Implementation
        fun open(path: String, flags: Int, mode: Int): FileDescriptor {
            if (denyStaging && File(path).name == ".subscription-mutation.preparing") {
                throw ErrnoException("open", OsConstants.EACCES)
            }
            if (flags == OsConstants.O_RDONLY && File(path).isDirectory) return directoryFd
            return Shadow.directlyOn(
                Os::class.java,
                "open",
                ClassParameter.from(String::class.java, path),
                ClassParameter.from(Int::class.javaPrimitiveType!!, flags),
                ClassParameter.from(Int::class.javaPrimitiveType!!, mode),
            )
        }

        @JvmStatic
        @Implementation
        fun fsync(fd: FileDescriptor) {
            if (fd !== directoryFd) {
                Shadow.directlyOn<Void, Os>(Os::class.java, "fsync", ClassParameter.from(FileDescriptor::class.java, fd))
            }
        }

        @JvmStatic
        @Implementation
        fun close(fd: FileDescriptor) {
            if (fd !== directoryFd) {
                Shadow.directlyOn<Void, Os>(Os::class.java, "close", ClassParameter.from(FileDescriptor::class.java, fd))
            }
        }
    }
}
