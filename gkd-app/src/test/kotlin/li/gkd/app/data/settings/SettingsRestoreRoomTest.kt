package li.gkd.app.data.settings

import android.app.Application
import androidx.room3.Room
import androidx.room3.withWriteTransaction
import androidx.sqlite.driver.AndroidSQLiteDriver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import li.gkd.app.data.subscription.SubscriptionRefreshDirectorySyncShadow
import li.gkd.app.store.AppStore
import li.gkd.app.util.FolderUtils
import li.gkd.db.AppDb
import li.gkd.db.Db
import li.gkd.db.Migration14To15
import li.gkd.db.SubsItem
import li.gkd.db.initialize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = Application::class,
    shadows = [SubscriptionRefreshDirectorySyncShadow::class],
    instrumentedPackages = ["li.gkd.app.testisolated.settingsrestore"],
)
class SettingsRestoreRoomTest {
    private fun open(path: File): AppDb = Room.databaseBuilder(
        RuntimeEnvironment.getApplication(), AppDb::class.java, path.absolutePath,
    ).addMigrations(Migration14To15)
        .setDriver(AndroidSQLiteDriver())
        .setQueryCoroutineContext(Dispatchers.IO)
        .build()

    private fun defaults() = SettingsStore(actionToast = "GKD", customNotifTitle = "GKD", updateChannel = 0)

    @Test
    fun rollbackAndReopenFollowRoomDecisionEvenAfterPartialPublication() = runBlocking {
        withTimeout(30_000) {
            val root = RuntimeEnvironment.getApplication().filesDir
            val path = root.resolve("settings-restore.db")
            val store = root.resolve("restore-store").apply { mkdirs() }
            val count = store.resolve("action_count.txt").apply { writeText("7") }
            val list = store.resolve("block_match_app_list.txt")
            val stage = store.resolve(".settings-restore")
            val entries = linkedMapOf(count.name to "123", list.name to "imported.app")
            val item = SubsItem(id = 456, order = 0)
            val first = open(path)
            val writer = SupervisorJob()
            try {
                val dao = first.settingsRestoreDao()
                val repository = SettingsRepository(store, CoroutineScope(writer + Dispatchers.IO), ::defaults, ::emptySet)
                val failure = runCatching {
                    repository.withBackupRestore(dao, {}, { entries }) { record ->
                        first.withWriteTransaction {
                            first.subsItemDao().upsert(item)
                            record()
                            assertTrue(dao.pending() != null)
                            assertEquals("7", count.readText())
                            assertEquals(7L, repository.actionCount.value)
                            assertFalse(list.exists())
                            throw IOException("rollback fixture")
                        }
                    }
                }.exceptionOrNull()
                assertEquals("rollback fixture", failure?.message)
                assertNull(dao.pending())
                assertTrue(first.subsItemDao().queryAll().isEmpty())
                assertEquals("7", count.readText())
                assertEquals(7L, repository.actionCount.value)
                assertFalse(stage.exists())

                // Stop exactly at COMMIT. Reopen using a fresh Room instance and no in-memory state.
                val journal = SettingsRestoreJournal(store, dao) {}
                val marker = journal.stage(entries)
                assertTrue(marker.manifest.matches(Regex("[0-9a-f]{64}")))
                assertEquals("7", stage.resolve("before-${count.name}").readText())
                assertFalse(stage.resolve("before-${list.name}").exists())
                first.withWriteTransaction {
                    first.subsItemDao().upsert(item)
                    journal.record(marker)
                }
                assertEquals("7", count.readText())
                assertFalse(list.exists())
            } finally {
                writer.cancelAndJoin()
                first.close()
            }

            val second = open(path)
            try {
                val dao = second.settingsRestoreDao()
                val marker = checkNotNull(dao.pending())
                assertEquals(item, second.subsItemDao().queryAll().single())
                // The second rename fails after the first live file is already replaced.
                assertTrue(list.mkdir())
                list.resolve("block").writeText("occupied")
                val journal = SettingsRestoreJournal(store, dao) {}
                assertTrue(runCatching { journal.recover() }.isFailure)
                assertEquals(marker, dao.pending())
                assertEquals("123", count.readText())
                assertTrue(stage.isDirectory)
                assertTrue(list.resolve("block").delete())
                assertTrue(list.delete())
            } finally {
                second.close()
            }

            val third = open(path)
            val reopenedWriter = SupervisorJob()
            try {
                val dao = third.settingsRestoreDao()
                val journal = SettingsRestoreJournal(store, dao) {}
                journal.recover()
                assertEquals(item, third.subsItemDao().queryAll().single())
                assertNull(dao.pending())
                assertFalse(stage.exists())
                assertEquals("123", count.readText())
                assertEquals("imported.app", list.readText())
                journal.recover()
                val loaded = SettingsRepository(store, CoroutineScope(reopenedWriter + Dispatchers.IO), ::defaults, ::emptySet)
                assertEquals(123L, loaded.actionCount.value)
                assertEquals(setOf("imported.app"), loaded.blockMatchAppList.value)
            } finally {
                reopenedWriter.cancelAndJoin()
                third.close()
            }
        }
    }

    @Test
    fun appStoreCannotPreloadOrWriteThroughFailedStartupRecovery() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        ReflectionHelpers.setStaticField(FolderUtils::class.java, "storageRoot", context.filesDir)
        Db.initialize(context, FolderUtils.dbFolder.resolve("startup-restore.db").absolutePath)
        val store = FolderUtils.storeFolder
        val count = store.resolve("action_count.txt").apply { writeText("7") }
        val journal = SettingsRestoreJournal(store, Db.settingsRestoreDao) {}
        val marker = journal.stage(mapOf(count.name to "55"))
        Db.withTransaction { journal.record(marker) }
        assertTrue(runCatching { AppStore.actionCountFlow }.isFailure)
        val source = store.resolve(".settings-restore/after-action_count.txt")
        source.writeText("56")
        assertTrue(runCatching { AppStore.recoverInterruptedRestore() }.isFailure)
        assertTrue(runCatching { AppStore.incrementActionCount() }.isFailure)
        assertEquals("7", count.readText())
        assertEquals(marker, Db.settingsRestoreDao.pending())
        source.writeText("55")
        AppStore.recoverInterruptedRestore()
        assertEquals("55", count.readText())
        assertNull(Db.settingsRestoreDao.pending())
        assertFalse(store.resolve(".settings-restore").exists())
    }
}
