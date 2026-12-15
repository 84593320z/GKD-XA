package li.gkd.app.feature.snapshot

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import li.gkd.app.platform.lifecycle.ResumedActivityRef
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SnapshotPendingActionTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun downloadWaitsForResumeWhenActivityPausesDuringArchiveBuild() = runBlocking {
        val resumedActivity = ResumedActivityRef<Any>()
        val previousActivity = Any()
        val nextActivity = Any()
        resumedActivity.onResume(previousActivity)

        val archiveBuild = CompletableDeferred<File>()
        val actionConsumed = CompletableDeferred<Any>()
        val waitingForResume = CompletableDeferred<Unit>()
        val action = async(start = CoroutineStart.UNDISPATCHED) {
            val archive = archiveBuild.await()
            consumeSnapshotArchiveWhenResumed(
                archive = archive,
                awaitResumed = {
                    waitingForResume.complete(Unit)
                    resumedActivity.await()
                },
                consume = { activity, file ->
                    assertTrue(file.exists())
                    actionConsumed.complete(activity)
                    true
                },
                delete = { file -> assertTrue(file.delete()) },
            )
        }

        val archive = temporaryFolder.newFile("snapshot.zip").apply { writeText("archive") }
        resumedActivity.onPause(previousActivity)
        archiveBuild.complete(archive)
        waitingForResume.await()

        assertFalse(action.isCompleted)
        assertTrue(archive.exists())
        resumedActivity.onResume(nextActivity)

        assertTrue(action.await())
        assertSame(nextActivity, actionConsumed.await())
        assertFalse(archive.exists())
    }

    @Test
    fun unsuccessfulSaveRetainsTheArchive() = runBlocking {
        val archive = temporaryFolder.newFile("snapshot.zip").apply { writeText("archive") }
        val saved = consumeSnapshotArchiveOnSuccess(
            archive = archive,
            consume = { false },
            delete = { error("Archive must be retained when save fails") },
        )

        assertFalse(saved)
        assertTrue(archive.exists())
    }

    @Test
    fun cancellingDuringSaveRetainsTheArchive() = runBlocking {
        val archive = temporaryFolder.newFile("snapshot.zip").apply { writeText("archive") }
        val saveStarted = CompletableDeferred<Unit>()
        val action = async(start = CoroutineStart.UNDISPATCHED) {
            consumeSnapshotArchiveOnSuccess(
                archive = archive,
                consume = {
                    saveStarted.complete(Unit)
                    awaitCancellation()
                },
                delete = { error("Archive must be retained when save is canceled") },
            )
        }

        saveStarted.await()
        action.cancelAndJoin()

        assertTrue(archive.exists())
    }

    @Test
    fun cancellingWhileWaitingForResumeRetainsTheArchive() = runBlocking {
        val resumedActivity = ResumedActivityRef<Any>()
        val previousActivity = Any()
        resumedActivity.onResume(previousActivity)
        resumedActivity.onPause(previousActivity)

        val archive = temporaryFolder.newFile("snapshot.zip").apply { writeText("archive") }
        val waitingForResume = CompletableDeferred<Unit>()
        var consumeCalled = false
        val action = async(start = CoroutineStart.UNDISPATCHED) {
            consumeSnapshotArchiveWhenResumed(
                archive = archive,
                awaitResumed = {
                    waitingForResume.complete(Unit)
                    resumedActivity.await()
                },
                consume = { _, _ ->
                    consumeCalled = true
                    true
                },
                delete = { file -> assertTrue(file.delete()) },
            )
        }

        waitingForResume.await()
        yield()
        assertFalse(action.isCompleted)
        action.cancelAndJoin()

        assertFalse(consumeCalled)
        assertTrue(archive.exists())
    }
}
