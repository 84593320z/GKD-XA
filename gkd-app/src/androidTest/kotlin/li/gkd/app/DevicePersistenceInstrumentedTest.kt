package li.gkd.app

import android.Manifest
import android.content.ContentUris
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import li.gkd.app.data.RawSubscription
import li.gkd.app.data.backup.BackupManager
import li.gkd.app.data.subscription.SubscriptionRepository
import li.gkd.app.data.subscription.SubscriptionResult
import li.gkd.app.service.ExposeService
import li.gkd.app.util.FolderUtils
import li.gkd.app.util.SystemDownloads
import li.gkd.db.Db
import li.gkd.db.SubsItem
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DevicePersistenceInstrumentedTest {
    @Test
    fun missingBodyRecoversAfterOfflineImportAndAiRoundTrips() = checkMissingBodyAndAiRoundTrip()

    @Test
    @Suppress("DEPRECATION")
    fun downloadsPublishCompleteFilesAndCleanUpFailedWrites() = runBlocking {
        withTimeout(120_000) { appRuntimeReady.await() }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val source = context.cacheDir.resolve("gkd-download-${UUID.randomUUID()}.zip")
        val legacy = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).resolve(source.name)
        check(source.createNewFile())
        try {
            ZipOutputStream(FileOutputStream(source)).use { output ->
                output.putNextEntry(ZipEntry("fixture.txt"))
                output.write("device publication test".encodeToByteArray())
                output.closeEntry()
            }
            val bytes = source.readBytes()
            val canPublish = if (Build.VERSION.SDK_INT < 29) {
                val read = context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
                val write = context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
                val actual = when {
                    read && write -> "granted"
                    write -> "write-only"
                    read -> "read-only"
                    else -> "denied"
                }
                InstrumentationRegistry.getArguments().getString("gkdLegacyStorage")?.let { expected ->
                    assertEquals("Unexpected target app permissions", expected, actual)
                }
                read && write
            } else true
            assertEquals(canPublish, SystemDownloads.canSave())
            if (!canPublish) {
                // On a pre-Q install without storage permission no file may be consumed.
                assertNull(SystemDownloads.save(source))
                assertArrayEquals(bytes, source.readBytes())
                return@runBlocking
            }
            fun legacyStagingNames(): Set<String> = checkNotNull(legacy.parentFile?.list { _, name ->
                (name.startsWith(".gkd-export-") && name.endsWith(".tmp")) || name == ".${source.name}.pending"
            }).toSet()
            val before = if (Build.VERSION.SDK_INT < 29) legacyStagingNames() else emptySet()
            if (Build.VERSION.SDK_INT >= 29) check(downloadRows(source.name).isEmpty())
            else check(!legacy.exists())
            try {
                assertEquals(source.name, SystemDownloads.save(source))
                assertArrayEquals(bytes, source.readBytes())
                if (Build.VERSION.SDK_INT >= 29) {
                    val (uri, pending) = downloadRows(source.name).single()
                    assertEquals(0, pending)
                    assertArrayEquals(bytes, context.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
                    assertEquals(1, context.contentResolver.delete(uri, null, null))
                } else {
                    assertArrayEquals(bytes, legacy.readBytes())
                    assertTrue("Legacy publication left a staging file", (legacyStagingNames() - before).isEmpty())
                    check(legacy.delete())
                }
                // Opening a missing source fails after MediaStore insert or legacy temp creation.
                check(source.delete())
                val failure = runCatching { SystemDownloads.save(source) }.exceptionOrNull()
                assertTrue("Missing input should fail the copy: $failure", failure is IOException)
                if (Build.VERSION.SDK_INT >= 29) {
                    assertTrue(downloadRows(source.name).isEmpty())
                } else {
                    assertFalse(legacy.exists())
                    assertTrue("Failed copy left a staging file", (legacyStagingNames() - before).isEmpty())
                }
            } finally {
                if (Build.VERSION.SDK_INT >= 29) {
                    downloadRows(source.name).forEach { (uri, _) -> context.contentResolver.delete(uri, null, null) }
                } else if (legacy.isFile && legacy.readBytes().contentEquals(bytes)) {
                    legacy.delete()
                }
            }
        } finally {
            source.delete()
        }
    }

    @RequiresApi(29)
    @Suppress("DEPRECATION")
    private fun downloadRows(name: String): List<Pair<Uri, Int>> {
        val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val cursor = checkNotNull(resolver.query(
            MediaStore.setIncludePending(collection),
            arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.IS_PENDING),
            "${MediaStore.MediaColumns.DISPLAY_NAME}=?",
            arrayOf(name), null,
        ))
        return cursor.use {
            buildList {
                while (it.moveToNext()) add(ContentUris.withAppendedId(collection, it.getLong(0)) to it.getInt(1))
            }
        }
    }

    @Test
    fun subscriptionSaveDeleteAndBackupImport() = runBlocking {
        withTimeout(120_000) { appRuntimeReady.await() }
        SubscriptionRepository.awaitSnapshot()
        val id = 7_000_000L + System.currentTimeMillis() % 1_000_000
        val bodyFile = FolderUtils.subsFolder.resolve(id.toString() + ".json")
        SubscriptionRepository.saveWithItem(RawSubscription(id, "instrumented", 1), SubsItem(id = id, order = 0))
        assertTrue("body must be published on device", bodyFile.isFile)
        val entries = BackupManager.captureEntries()
        assertNotNull(entries["subscription/" + id + ".json"])
        assertTrue(SubscriptionRepository.delete(id) is SubscriptionResult.Success)
        assertFalse(bodyFile.exists())

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val archive = context.cacheDir.resolve("device-test-" + id + ".zip")
        ZipOutputStream(FileOutputStream(archive)).use { zip ->
            entries.forEach { (path, text) ->
                zip.putNextEntry(ZipEntry(path))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        val importResult = BackupManager.importWithConsent(
            uri = Uri.fromFile(archive),
            confirmImport = { true },
            confirmAi = { false },
        )
        assertNotNull(importResult)
        archive.delete()
        assertTrue("backup import must restore subscription metadata", Db.subsItemDao.queryAll().any { it.id == id })
        assertTrue("backup import must restore subscription body", bodyFile.isFile)
        assertTrue(SubscriptionRepository.delete(id) is SubscriptionResult.Success)
        assertFalse(Db.subsItemDao.queryAll().any { it.id == id })
    }

    @Test
    fun failedBodyPublishRollsBackSubscriptionRow() = runBlocking {
        withTimeout(120_000) { appRuntimeReady.await() }
        SubscriptionRepository.awaitSnapshot()
        val id = 8_000_000L + System.currentTimeMillis() % 1_000_000
        val obstruction = FolderUtils.subsFolder.resolve(id.toString() + ".json")
        assertTrue(obstruction.mkdir())
        try {
            val result = runCatching {
                SubscriptionRepository.saveWithItem(RawSubscription(id, "rollback", 1), SubsItem(id = id, order = 0))
            }
            assertTrue("publishing over a directory must fail", result.isFailure)
            assertFalse(Db.subsItemDao.queryAll().any { it.id == id })
        } finally {
            obstruction.deleteRecursively()
        }
    }

    @Test
    fun exposeServiceCanStartAfterApplicationInitialization() {
        runBlocking { withTimeout(120_000) { appRuntimeReady.await() } }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = ExposeService.exposeIntent(99).apply {
            putExtra(ExposeService.TOKEN_EXTRA, "invalid-test-token")
        }
        context.startForegroundService(intent)
        android.os.SystemClock.sleep(1_000)
        assertNotNull(context.packageManager.getServiceInfo(android.content.ComponentName(context, ExposeService::class.java), 0))
        context.stopService(intent)
    }
}
