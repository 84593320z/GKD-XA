package li.gkd.app.data.backup

import android.app.Application
import android.content.ContextWrapper
import android.net.Uri
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import li.gkd.app.App
import li.gkd.app.data.subscription.SubscriptionFileStore
import li.gkd.app.data.subscription.SubscriptionRefreshDirectorySyncShadow
import li.gkd.app.data.subscription.SubscriptionRepository
import li.gkd.app.data.subscription.SubscriptionResult
import li.gkd.app.store.AppStore
import li.gkd.app.text.UiStrings
import li.gkd.app.ui.share.safeUiErrorMessage
import li.gkd.app.util.FolderUtils
import li.gkd.db.Db
import li.gkd.db.LOCAL_SUBS_ID
import li.gkd.db.SubsAppConfig
import li.gkd.db.SubsItem
import li.gkd.db.initialize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.ByteArrayInputStream
import java.util.zip.ZipFile

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = Application::class,
    shadows = [SubscriptionRefreshDirectorySyncShadow::class],
    instrumentedPackages = ["li.gkd.app.testisolated.backup"],
)
class BackupRecoveryRoundTripTest {
    @Test
    fun missingBodiesWarnOnExportAndSurviveImportFailureUntilManualRefresh() = runBlocking {
        withTimeout(30_000) {
            val context = RuntimeEnvironment.getApplication()
            ContextWrapper::class.java.getDeclaredField("mBase").apply { isAccessible = true }
                .set(App(), context.baseContext)
            ReflectionHelpers.setStaticField(FolderUtils::class.java, "storageRoot", context.filesDir)
            FolderUtils.storeFolder.resolve("block_match_app_list.txt").writeText("")
            Db.initialize(context, FolderUtils.dbFolder.resolve("backup-roundtrip.db").absolutePath)
            AppStore.recoverInterruptedRestore()
            val url = "https://127.0.0.1:1/feed.json"
            val recoverable = SubsItem(id = 41, order = 1, updateUrl = url, enable = true, enableUpdate = false)
            val orphan = SubsItem(id = 42, order = 2, enable = true)
            val override = SubsAppConfig(false, recoverable.id, "app.one")
            Db.subsItemDao.upsert(SubsItem(LOCAL_SUBS_ID, order = 0), recoverable, orphan)
            Db.subsAppConfigDao.upsert(override, override.copy(subsId = orphan.id))
            SubscriptionRepository.initialize()

            val warnings = mutableListOf<Int>()
            val archive = BackupManager.exportData { count ->
                warnings += count
                // A prompt can be suspended indefinitely. No backup lock may be held here.
                assertNotNull(BackupManager.captureEntries()["backup-warning.txt"])
            }
            assertEquals(listOf(2), warnings)
            ZipFile(archive).use { zip ->
                assertNull(zip.getEntry("subscription/41.json"))
                assertNull(zip.getEntry("subscription/42.json"))
                assertNotNull(zip.getEntry("subscription/$LOCAL_SUBS_ID.json"))
                val warning = zip.getInputStream(zip.getEntry("backup-warning.txt")).bufferedReader().use { it.readText() }
                assertEquals(UiStrings.backup_export_missing_bodies(2), warning)
            }
            assertTrue(SubscriptionRepository.delete(recoverable.id, orphan.id) is SubscriptionResult.Success)
            // Make the real post-commit refresh fail deterministically before it can access the network.
            val duplicate = SubsItem(id = 43, order = 3, updateUrl = url)
            Db.subsItemDao.upsert(duplicate)
            val uri = Uri.parse("content://backup-test/roundtrip.zip")
            Shadows.shadowOf(context.contentResolver).registerInputStream(uri, ByteArrayInputStream(archive.readBytes()))
            val result = checkNotNull(BackupManager.importWithConsent(
                uri = uri,
                confirmImport = { preview ->
                    assertEquals(listOf("127.0.0.1"), preview.updateUrlHosts)
                    assertFalse(preview.prepared.dbData!!.subsItems.single { it.id == recoverable.id }.enable)
                    true
                },
                confirmAi = { false },
            ))
            FolderUtils.deleteSharedFile(archive)
            val expected = recoverable.copy(enable = false)
            assertNull(result.refreshError)
            assertEquals(listOf(expected), result.pendingRefreshItems)
            assertEquals(1, result.skippedCount)
            val errors = SubscriptionRepository.awaitSnapshot().updateErrors
            assertEquals(setOf(recoverable.id), errors.keys)
            assertEquals(UiStrings.subscription_duplicate_link, safeUiErrorMessage(errors.getValue(recoverable.id)))
            assertEquals(expected, Db.subsItemDao.queryAll().single { it.id == recoverable.id })
            assertEquals(listOf(override), Db.subsAppConfigDao.queryAll())
            assertTrue(SubscriptionFileStore.load(recoverable.id).isRecoveryPlaceholderFor(expected))
            assertTrue(SubscriptionRepository.delete(duplicate.id) is SubscriptionResult.Success)

            val pendingArchive = BackupManager.exportData { warnings += it }
            assertEquals(listOf(2, 1), warnings)
            ZipFile(pendingArchive).use { assertNull(it.getEntry("subscription/41.json")) }
            FolderUtils.deleteSharedFile(pendingArchive)

            HttpClient(MockEngine { request ->
                assertEquals(url, request.url.toString())
                respond("""{"id":41,"name":"Recovered","version":0}""")
            }).use { client ->
                assertEquals(
                    SubscriptionResult.Success(SubscriptionResult.SuccessKind.Refreshed, count = 1),
                    SubscriptionRepository.refresh { client },
                )
            }
            assertEquals("Recovered", SubscriptionFileStore.load(recoverable.id).name)
            assertFalse(recoverable.id in SubscriptionRepository.awaitSnapshot().updateErrors)
            assertFalse(Db.subsItemDao.queryAll().single { it.id == recoverable.id }.enable)
            assertEquals(listOf(override), Db.subsAppConfigDao.queryAll())
            val complete = BackupManager.exportData { warnings += it }
            assertEquals(listOf(2, 1), warnings)
            ZipFile(complete).use { zip ->
                assertNotNull(zip.getEntry("subscription/41.json"))
                assertNull(zip.getEntry("backup-warning.txt"))
            }
            FolderUtils.deleteSharedFile(complete)
        }
    }
}
