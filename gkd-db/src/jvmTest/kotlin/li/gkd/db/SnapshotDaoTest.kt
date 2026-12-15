package li.gkd.db

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

class SnapshotDaoTest {
    @Test
    fun queryCapturedAtUsesPrimaryKeyAndReturnsNullWhenMissing() = runBlocking {
        val directory = Files.createTempDirectory("snapshot-captured-at-lookup")
        val database = Room.databaseBuilder<AppDb>(directory.resolve("test.db").toString())
            .setDriver(BundledSQLiteDriver())
            .setQueryCoroutineContext(Dispatchers.IO)
            .build()
        try {
            val dao = database.snapshotDao()
            dao.insert(Snapshot(900, "sample.app", null, 1, 1, false, capturedAt = 777L))

            assertEquals(777L, dao.queryCapturedAt(900L))
            assertEquals(null, dao.queryCapturedAt(901L))
        } finally {
            database.close()
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun diagnosticsFilterByCapturedTimeAndFallBackToLegacyId() = runBlocking {
        val directory = Files.createTempDirectory("snapshot-diagnostics-time")
        val database = Room.databaseBuilder<AppDb>(directory.resolve("test.db").toString())
            .setDriver(BundledSQLiteDriver())
            .setQueryCoroutineContext(Dispatchers.IO)
            .build()
        try {
            val dao = database.snapshotDao()
            dao.insert(
                Snapshot(900, "sample.app", null, 1, 1, false, capturedAt = 150),
                Snapshot(50, "sample.app", null, 1, 1, false, capturedAt = 150),
                Snapshot(101, "sample.app", null, 1, 1, false),
                Snapshot(300, "sample.app", null, 1, 1, false),
                Snapshot(150, "sample.app", null, 1, 1, false, capturedAt = 201),
                Snapshot(200, "sample.app", null, 1, 1, false, capturedAt = 99),
            )

            assertEquals(
                listOf(900L, 101L, 50L),
                dao.queryForDiagnostics(limit = 10, since = 100, until = 200).map { it.id },
            )
            assertEquals(
                listOf(101L, 50L),
                dao.queryForDiagnostics(limit = 2, since = 100, until = 200, offset = 1).map { it.id },
            )
        } finally {
            database.close()
            directory.toFile().deleteRecursively()
        }
    }
}
