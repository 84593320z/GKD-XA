package li.gkd.app.util

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

import li.gkd.app.data.GithubPoliciesAsset
import li.gkd.app.store.GithubUploadRecoveryStore
import li.gkd.app.ui.component.GithubUploadItem
import li.gkd.app.ui.component.GithubUploadState
import li.gkd.app.ui.component.GithubUploadStatus
import li.gkd.app.ui.component.githubUploadCancellationOutcome
import li.gkd.app.ui.component.uploadGithubItem

class GithubUploadTest {
    @Test
    fun uploadValidationRejectsOversizedArchiveBeforeNetwork() {
        val file = Files.createTempFile("gkd-upload", ".zip").toFile()
        try {
            java.io.RandomAccessFile(file, "rw").use { it.setLength(Github.MAX_UPLOAD_BYTES + 1) }
            assertThrows(IllegalArgumentException::class.java) {
                validateGithubUploadFile(file)
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun uploadValidationReturnsKnownSizeForRegularArchive() {
        val file = Files.createTempFile("gkd-upload", ".zip").toFile()
        try {
            file.writeBytes(byteArrayOf(1, 2, 3))
            assertEquals(3L, validateGithubUploadFile(file))
        } finally {
            file.delete()
        }
    }

    @Test
    fun uploadReturnsAssetOnlyAfterEveryStepSucceeds() {
        val server = FakeGithubUploadServer()

        val asset = withUploadFile { file ->
            runBlocking { Github.uploadFileToGithub("cookie", file, {}, server.client) }
        }

        assertEquals(42, asset.id)
        assertEquals(listOf(POLICIES, STORAGE, CONFIRM, GRAPHQL, GRAPHQL, GRAPHQL), server.requests)
    }

    @Test
    fun rejectedPolicyRequestStopsUpload() {
        val server = FakeGithubUploadServer(policiesStatus = HttpStatusCode.UnprocessableEntity)

        val error = withUploadFile { file -> uploadFailure(server, file) }

        assertEquals(422, error.statusCode)
        assertEquals(listOf(POLICIES), server.requests)
    }

    @Test
    fun expiredCookieIsReportedAsCookieFailure() {
        val server = FakeGithubUploadServer(policiesStatus = HttpStatusCode.Unauthorized)

        withUploadFile { file ->
            assertThrows(GithubCookieException::class.java) {
                runBlocking { Github.uploadFileToGithub("cookie", file, {}, server.client) }
            }
        }

        assertEquals(listOf(POLICIES), server.requests)
    }

    @Test
    fun rejectedStorageUploadIsNotConfirmed() {
        val server = FakeGithubUploadServer(storageStatus = HttpStatusCode.Forbidden)

        val error = withUploadFile { file -> uploadFailure(server, file) }

        assertEquals(403, error.statusCode)
        assertEquals(listOf(POLICIES, STORAGE), server.requests)
    }

    @Test
    fun rejectedAssetConfirmationDoesNotProduceLink() {
        val server = FakeGithubUploadServer(confirmStatus = HttpStatusCode.InternalServerError)

        val error = withUploadFile { file -> uploadFailure(server, file) }

        assertEquals(500, error.statusCode)
        assertEquals(listOf(POLICIES, STORAGE, CONFIRM), server.requests)
    }

    @Test
    fun confirmedAssetCallbackRunsBeforeBestEffortCommentCleanup() {
        var confirmedCallbacks = 0
        val server = FakeGithubUploadServer(
            onGraphqlRequest = { assertEquals(1, confirmedCallbacks) },
        )

        val asset = withUploadFile { file ->
            runBlocking {
                Github.uploadFileToGithub(
                    cookie = "cookie",
                    file = file,
                    listener = {},
                    httpClient = server.client,
                    onConfirmedAsset = { confirmed ->
                        assertEquals(42, confirmed.id)
                        confirmedCallbacks++
                    },
                )
            }
        }

        assertEquals(42, asset.id)
        assertEquals(1, confirmedCallbacks)
        assertEquals(listOf(POLICIES, STORAGE, CONFIRM, GRAPHQL, GRAPHQL, GRAPHQL), server.requests)
    }

    @Test
    fun recoveryJournalRejectsUnsafeValuesAndDeletesItsFinalRecord() {
        val directory = Files.createTempDirectory("gkd-upload-recovery-contract").toFile()
        val file = directory.resolve("journal.json")
        val store = GithubUploadRecoveryStore(file) {}
        val record = li.gkd.app.store.GithubUploadRecoveryRecord(
            persistenceKey = "snapshot:" + "e".repeat(64),
            link = "https://i.gkd.li/i/42",
        )
        try {
            runBlocking { store.put(record) }
            assertEquals(listOf(record), store.load())
            runBlocking { store.remove(record.persistenceKey, record.link) }
            assertFalse(file.exists())
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { store.put(record.copy(persistenceKey = "snapshot:private.app")) }
            }
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { store.put(record.copy(link = "https://github.com/private/upload/42")) }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun confirmedRecoveryUsesTheFinalizedArchiveVersionKey() {
        val directory = Files.createTempDirectory("gkd-upload-recovery-version").toFile()
        val recoveryFile = directory.resolve("journal.json")
        val recoveryStore = GithubUploadRecoveryStore(recoveryFile) {}
        val asset = GithubPoliciesAsset(42, "https://github.com/user-attachments/files/42/file.zip")
        val queuedKey = "snapshot:" + "a".repeat(64)
        val archiveKey = "snapshot:" + "b".repeat(64)
        var currentKey = queuedKey
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val state = GithubUploadState(
            scope = scope,
            onOpenCookieHelp = {},
            cookieFlowOverride = MutableStateFlow("cookie"),
            recoveryStore = recoveryStore,
            fileUploader = { _, _, _, onConfirmed ->
                currentKey = archiveKey
                onConfirmed(asset)
                asset
            },
        )
        val item = GithubUploadItem(
            label = "snapshot",
            getFile = { File("unused.zip") },
            releaseFile = {},
            onSuccessResult = { false },
            persistenceKeyProvider = { currentKey },
            showHref = { "https://i.gkd.li/i/" + it.id },
        )
        try {
            runBlocking {
                assertEquals(true, state.startTask(item))
                withTimeout(5_000) { state.statusFlow.filterIsInstance<GithubUploadStatus.Finished>().first() }
                assertEquals(archiveKey, recoveryStore.load().single().persistenceKey)
                assertEquals("https://i.gkd.li/i/42", recoveryStore.load().single().link)
            }
        } finally {
            scope.cancel()
            directory.deleteRecursively()
        }
    }

    @Test
    fun cleanupHttpFailureStillReturnsAssetAndAttemptsDelete() {
        val server = FakeGithubUploadServer(graphqlReplies = listOf(
            GraphqlReply(COMMENT_BODY),
            GraphqlReply(status = HttpStatusCode.InternalServerError),
            GraphqlReply(DELETE_BODY),
        ))

        val asset = uploadSuccessfully(server)

        assertEquals(42, asset.id)
        assertEquals(listOf(POLICIES, STORAGE, CONFIRM, GRAPHQL, GRAPHQL, GRAPHQL), server.requests)
    }

    @Test
    fun commentGraphqlErrorsAndNullOrMissingPayloadDoNotFailConfirmedUpload() {
        val invalidCommentReplies = listOf(
            GraphqlReply("""{"errors":[{"message":"sensitive"}]}"""),
            GraphqlReply("""{"data":{"addComment":null}}"""),
            GraphqlReply("""{"data":{}}"""),
        )

        for (reply in invalidCommentReplies) {
            val server = FakeGithubUploadServer(graphqlReplies = listOf(reply))

            val asset = uploadSuccessfully(server)

            assertEquals(42, asset.id)
            assertEquals(listOf(POLICIES, STORAGE, CONFIRM, GRAPHQL), server.requests)
        }
    }

    @Test
    fun subscriptionGraphqlErrorsDoNotPreventCommentDeletion() {
        val server = FakeGithubUploadServer(graphqlReplies = listOf(
            GraphqlReply(COMMENT_BODY),
            GraphqlReply("""{"errors":[{"message":"sensitive"}],"data":{"updateIssueSubscription":null}}"""),
            GraphqlReply(DELETE_BODY),
        ))

        val asset = uploadSuccessfully(server)

        assertEquals(42, asset.id)
        assertEquals(listOf(POLICIES, STORAGE, CONFIRM, GRAPHQL, GRAPHQL, GRAPHQL), server.requests)
    }

    @Test
    fun missingAndNullCleanupPayloadsStillAttemptLaterMutations() {
        val server = FakeGithubUploadServer(graphqlReplies = listOf(
            GraphqlReply(COMMENT_BODY),
            GraphqlReply("""{"data":{}}"""),
            GraphqlReply("""{"data":{"deleteIssueComment":null}}"""),
        ))

        val asset = uploadSuccessfully(server)

        assertEquals(42, asset.id)
        assertEquals(listOf(POLICIES, STORAGE, CONFIRM, GRAPHQL, GRAPHQL, GRAPHQL), server.requests)
    }

    @Test
    fun subscriptionTransportExceptionDoesNotPreventCommentDeletion() {
        val server = FakeGithubUploadServer(graphqlReplies = listOf(
            GraphqlReply(COMMENT_BODY),
            GraphqlReply(failure = IOException("Authorization: secret")),
            GraphqlReply(DELETE_BODY),
        ))

        val asset = uploadSuccessfully(server)

        assertEquals(42, asset.id)
        assertEquals(listOf(POLICIES, STORAGE, CONFIRM, GRAPHQL, GRAPHQL, GRAPHQL), server.requests)
    }

    @Test
    fun cleanupCancellationCarriesConfirmedAsset() {
        val cancellation = CancellationException("cancelled")
        val server = FakeGithubUploadServer(graphqlReplies = listOf(
            GraphqlReply(COMMENT_BODY),
            GraphqlReply(failure = cancellation),
        ))

        val thrown = assertThrows(CancellationException::class.java) {
            uploadSuccessfully(server)
        }

        assertEquals(cancellation.message, thrown.message)
        assertEquals(42, thrown.githubUploadConfirmedAssetOrNull()?.id)
        assertEquals(listOf(POLICIES, STORAGE, CONFIRM, GRAPHQL, GRAPHQL), server.requests)
    }

    @Test
    fun cleanupJobCancellationCallsSuccessCallbackOnceAndRethrowsSameCancellation() {
        val cancellation = CancellationException("cancelled")

        withUploadFile { file ->
            lateinit var uploadJob: Job
            var uploaderCancellation: CancellationException? = null
            var stateCancellation: CancellationException? = null
            var callbackCount = 0
            var callbackAsset: li.gkd.app.data.GithubPoliciesAsset? = null
            val events = mutableListOf<String>()
            val server = FakeGithubUploadServer(
                graphqlReplies = listOf(
                    GraphqlReply(COMMENT_BODY),
                    GraphqlReply(UNSUBSCRIBE_BODY),
                ),
                onGraphqlRequest = { requestIndex ->
                    if (requestIndex == 1) uploadJob.cancel(cancellation)
                },
            )

            runBlocking {
                uploadJob = launch(start = CoroutineStart.LAZY) {
                    try {
                        uploadGithubItem(
                            item = GithubUploadItem(
                                label = "snapshot",
                                getFile = { file },
                                releaseFile = {},
                                onSuccessResult = { asset ->
                                    delay(1)
                                    callbackCount += 1
                                    callbackAsset = asset
                                    events += "success"
                                    true
                                },
                            ),
                            cookie = "cookie",
                            onProgress = {},
                        ) { uploadCookie, uploadFile, listener, onConfirmedAsset ->
                            try {
                                Github.uploadFileToGithub(uploadCookie, uploadFile, listener, server.client, onConfirmedAsset)
                            } catch (cancelled: CancellationException) {
                                uploaderCancellation = cancelled
                                throw cancelled
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        stateCancellation = cancelled
                        events += "cancelled"
                        throw cancelled
                    }
                }
                uploadJob.start()
                uploadJob.join()
            }

            assertEquals(listOf("success", "cancelled"), events)
            assertEquals(1, callbackCount)
            assertEquals(42, callbackAsset?.id)
            assertNotNull(uploaderCancellation)
            assertSame(uploaderCancellation, stateCancellation)
            assertEquals(listOf(POLICIES, STORAGE, CONFIRM, GRAPHQL, GRAPHQL), server.requests)
        }
    }

    @Test
    fun jobCancellationDuringSuccessCallbackPersistsAndIncludesConfirmedLink() {
        val cancellation = CancellationException("cancel during callback")
        val asset = GithubPoliciesAsset(42, "https://github.com/user-attachments/files/42/file.zip")
        lateinit var uploadJob: Job
        var callbackCount = 0
        var callbackAsset: GithubPoliciesAsset? = null
        var callbackCompleted = false
        var observedCancellation: CancellationException? = null
        val item = GithubUploadItem(
            label = "snapshot",
            getFile = { File("unused.zip") },
            releaseFile = {},
            onSuccessResult = { confirmedAsset ->
                uploadJob.cancel(cancellation)
                delay(1)
                callbackCount += 1
                callbackAsset = confirmedAsset
                callbackCompleted = true
                true
            },
        )

        runBlocking {
            uploadJob = launch(start = CoroutineStart.LAZY) {
                try {
                    uploadGithubItem(item, "cookie", {}, uploader = { _, _, _, onConfirmed -> onConfirmed(asset); asset })
                } catch (cancelled: CancellationException) {
                    observedCancellation = cancelled
                    throw cancelled
                }
            }
            uploadJob.start()
            uploadJob.join()
        }

        assertEquals(1, callbackCount)
        assertEquals(42, callbackAsset?.id)
        assertEquals(true, callbackCompleted)
        val cancelled = observedCancellation ?: throw AssertionError("Job cancellation was not propagated")
        val outcome = githubUploadCancellationOutcome(item, cancelled, itemIndex = 0, totalItems = 2)
        assertEquals(asset.shortHref, outcome.confirmedLink)
        assertEquals(1, outcome.skippedCount)
    }

    @Test
    fun confirmedCancellationIsNotCountedAsRetryAndIncludesConfirmedLink() {
        val asset = GithubPoliciesAsset(42, "https://github.com/user-attachments/files/42/file.zip")
        val item = GithubUploadItem(
            label = "snapshot",
            getFile = { error("unused") },
            releaseFile = {},
            showHref = { "confirmed:${it.id}" },
        )
        val confirmedCancellation = CancellationException("cancelled after confirmation").apply {
            attachGithubUploadConfirmedAsset(asset)
        }
        val confirmed = githubUploadCancellationOutcome(item, confirmedCancellation, itemIndex = 1, totalItems = 4)

        assertEquals("confirmed:42", confirmed.confirmedLink)
        assertEquals(2, confirmed.skippedCount)

        val unconfirmed = githubUploadCancellationOutcome(
            item,
            CancellationException("cancelled before confirmation"),
            itemIndex = 1,
            totalItems = 4,
        )
        assertNull(unconfirmed.confirmedLink)
        assertEquals(3, unconfirmed.skippedCount)
    }

    @Test
    fun confirmedSingleUploadCancellationKeepsFinishedLinkAndIsNotRetryable() {
        val asset = GithubPoliciesAsset(42, "https://github.com/user-attachments/files/42/file.zip")
        val cancellation = CancellationException("cancelled after confirmation")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val directory = Files.createTempDirectory("gkd-upload-cancel").toFile()
        val state = GithubUploadState(
            recoveryStore = GithubUploadRecoveryStore(directory.resolve("journal.json")) {},
            scope = scope,
            onOpenCookieHelp = {},
            cookieFlowOverride = MutableStateFlow("cookie"),
            fileUploader = { _, _, _, onConfirmed -> onConfirmed(asset); asset },
        )
        var callbackAsset: GithubPoliciesAsset? = null
        val item = GithubUploadItem(
            label = "snapshot",
            getFile = { File("unused.zip") },
            releaseFile = {},
            onSuccessResult = { confirmedAsset ->
                callbackAsset = confirmedAsset
                throw cancellation
            },
        )

        try {
            runBlocking {
                assertEquals(true, state.startTask(item))
                val finished = withTimeout(5_000) {
                    state.statusFlow.filterIsInstance<GithubUploadStatus.Finished>().first()
                }

                assertSame(asset, callbackAsset)

                assertEquals(listOf(asset.shortHref), finished.links)
                assertEquals(0, finished.remainingCount)
                assertEquals(true, finished.cancelled)
                assertEquals(false, state.startTask(item))
                assertSame(finished, state.statusFlow.value)
            }
        } finally {
            scope.cancel()
            directory.deleteRecursively()
        }
    }

    @Test
    fun throwingSuccessCallbackReportsFailureAndKeepsConfirmedLink() {
        val asset = GithubPoliciesAsset(42, "https://github.com/user-attachments/files/42/file.zip")
        var callbackCount = 0
        var uploaderCount = 0
        var persistenceFailure: Exception? = null
        val link = withUploadFile { file ->
            runBlocking {
                uploadGithubItem(
                    item = GithubUploadItem(
                        label = "snapshot",
                        getFile = { file },
                        releaseFile = {},
                        onSuccessResult = {
                            callbackCount += 1
                            throw IllegalStateException("local persistence failed")
                        },
                    ),
                    cookie = "cookie",
                    onProgress = {},
                    onPersistenceFailure = { _, failure -> persistenceFailure = failure },
                    uploader = { _, _, _, onConfirmed -> uploaderCount += 1; onConfirmed(asset); asset },
                )
            }
        }

        assertEquals(asset.shortHref, link)
        assertEquals(1, callbackCount)
        assertEquals(1, uploaderCount)
        assertEquals("local persistence failed", persistenceFailure?.message)
    }

    @Test
    fun falseSuccessCallbackReportsFailureAndKeepsConfirmedLink() {
        val asset = GithubPoliciesAsset(42, "https://github.com/user-attachments/files/42/file.zip")
        var callbackCount = 0
        var uploaderCount = 0
        var persistenceFailure: Exception? = null
        val link = withUploadFile { file ->
            runBlocking {
                uploadGithubItem(
                    item = GithubUploadItem(
                        label = "snapshot",
                        getFile = { file },
                        releaseFile = {},
                        onSuccessResult = { callbackCount += 1; false },
                    ),
                    cookie = "cookie",
                    onProgress = {},
                    onPersistenceFailure = { _, failure -> persistenceFailure = failure },
                    uploader = { _, _, _, onConfirmed -> uploaderCount += 1; onConfirmed(asset); asset },
                )
            }
        }

        assertEquals(asset.shortHref, link)
        assertEquals(1, callbackCount)
        assertEquals(1, uploaderCount)
        assertEquals("Confirmed GitHub asset was not saved locally", persistenceFailure?.message)
    }

    @Test
    fun localPersistenceFailureIsVisibleCopyableAndReconciledWithoutReupload() {
        val asset = GithubPoliciesAsset(42, "https://github.com/user-attachments/files/42/file.zip")
        val snapshotLink = "https://i.gkd.li/i/42"
        val recoveryFile = Files.createTempDirectory("gkd-upload-recovery").resolve("journal.json").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var uploaderCount = 0
        var saveCount = 0
        var reconciliationCount = 0
        val state = GithubUploadState(
            scope = scope,
            onOpenCookieHelp = {},
            cookieFlowOverride = MutableStateFlow("cookie"),
            fileUploader = { _, _, _, onConfirmed -> uploaderCount += 1; onConfirmed(asset); asset },
            recoveryStore = GithubUploadRecoveryStore(recoveryFile) {},
        )
        val item = GithubUploadItem(
            label = "snapshot",
            getFile = { File("unused.zip") },
            releaseFile = {},
            onSuccessResult = { saveCount += 1; false },
            reconcileConfirmedAsset = { confirmed ->
                assertSame(asset, confirmed)
                reconciliationCount += 1
                true
            },
            persistenceKey = "snapshot:" + "a".repeat(64),
            showHref = { snapshotLink },
        )

        try {
            runBlocking {
                assertEquals(true, state.startTask(item))
                val initial = withTimeout(5_000) {
                    state.statusFlow.filterIsInstance<GithubUploadStatus.Finished>().first()
                }
                assertEquals(listOf(snapshotLink), initial.links)
                assertEquals(1, initial.persistenceFailures.size)
                assertEquals(true, initial.persistenceFailures.single().message.contains("本地链接保存失败"))
                assertEquals(1, saveCount)

                state.closeUploadStatus()
                assertEquals(true, state.startTask(item))
                val blocked = withTimeout(5_000) {
                    state.statusFlow.filterIsInstance<GithubUploadStatus.Finished>().first()
                }
                assertEquals(listOf(snapshotLink), blocked.links)
                assertEquals(1, uploaderCount)
                assertEquals(1, saveCount)

                state.reconcilePersistenceFailure(blocked.persistenceFailures.single())
                val reconciled = withTimeout(5_000) {
                    state.statusFlow.filterIsInstance<GithubUploadStatus.Finished>().first {
                        !it.reconciliationInProgress && it.persistenceFailures.isEmpty()
                    }
                }
                assertEquals(listOf(snapshotLink), reconciled.links)
                assertEquals(1, reconciliationCount)
                assertEquals(1, uploaderCount)
            }
        } finally {
            scope.cancel()
            recoveryFile.parentFile.deleteRecursively()
        }
    }

    @Test
    fun confirmedAssetRecoverySurvivesStateRecreationAndReconcilesWithoutReupload() {
        val asset = GithubPoliciesAsset(42, "https://github.com/user-attachments/files/42/file.zip")
        val snapshotLink = "https://i.gkd.li/i/42"
        val recoveryFile = Files.createTempDirectory("gkd-upload-recovery").resolve("journal.json").toFile()
        val firstScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val secondScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var firstUploaderCount = 0
        var secondUploaderCount = 0
        var reconciliationCount = 0
        val firstState = GithubUploadState(
            scope = firstScope,
            onOpenCookieHelp = {},
            cookieFlowOverride = MutableStateFlow("cookie"),
            fileUploader = { _, _, _, onConfirmed -> firstUploaderCount += 1; onConfirmed(asset); asset },
            recoveryStore = GithubUploadRecoveryStore(recoveryFile) {},
        )
        val originalItem = GithubUploadItem(
            label = "snapshot",
            getFile = { File("unused.zip") },
            releaseFile = {},
            onSuccessResult = { false },
            persistenceKey = "snapshot:" + "b".repeat(64),
            previousAssetId = 7,
            showHref = { snapshotLink },
        )

        try {
            runBlocking {
                assertEquals(true, firstState.startTask(originalItem))
                val failed = withTimeout(5_000) {
                    firstState.statusFlow.filterIsInstance<GithubUploadStatus.Finished>().first()
                }
                assertEquals(listOf(snapshotLink), failed.links)
                assertEquals(true, failed.persistenceFailures.single().message.contains("本地链接保存失败"))
                assertEquals(1, firstUploaderCount)
                val durableRecord = GithubUploadRecoveryStore(recoveryFile).load().single()
                assertEquals("snapshot:" + "b".repeat(64), durableRecord.persistenceKey)
                assertEquals(snapshotLink, durableRecord.link)
                assertEquals(7, durableRecord.previousAssetId)
                assertEquals(false, recoveryFile.readText().contains("cookie"))

                val recreatedState = GithubUploadState(
                    scope = secondScope,
                    onOpenCookieHelp = {},
                    cookieFlowOverride = MutableStateFlow("cookie"),
                    fileUploader = { _, _, _, onConfirmed -> secondUploaderCount += 1; onConfirmed(asset); asset },
                    recoveryStore = GithubUploadRecoveryStore(recoveryFile) {},
                )
                val freshItem = GithubUploadItem(
                    label = "fresh snapshot item",
                    getFile = { File("must-not-upload.zip") },
                    releaseFile = {},
                    reconcileConfirmedLink = { link, previousAssetId ->
                        reconciliationCount += 1
                        assertEquals(snapshotLink, link)
                        assertEquals(7, previousAssetId)
                        true
                    },
                    persistenceKey = "snapshot:" + "b".repeat(64),
                    showHref = { snapshotLink },
                )
                assertEquals(true, recreatedState.startTask(freshItem))
                val recovered = withTimeout(5_000) {
                    recreatedState.statusFlow.filterIsInstance<GithubUploadStatus.Finished>().first()
                }
                assertEquals(listOf(snapshotLink), recovered.links)
                assertEquals(snapshotLink, recovered.persistenceFailures.single().link)
                assertNotNull(recovered.persistenceFailures.single().reconcile)
                assertEquals(0, secondUploaderCount)
                assertEquals(0, reconciliationCount)

                recreatedState.reconcilePersistenceFailure(recovered.persistenceFailures.single())
                val reconciled = withTimeout(5_000) {
                    recreatedState.statusFlow.filterIsInstance<GithubUploadStatus.Finished>().first {
                        !it.reconciliationInProgress && it.persistenceFailures.isEmpty()
                    }
                }
                assertEquals(listOf(snapshotLink), reconciled.links)
                assertEquals(1, reconciliationCount)
                assertEquals(0, secondUploaderCount)
                assertEquals(0, GithubUploadRecoveryStore(recoveryFile).load().size)
                assertFalse(recoveryFile.exists())
            }
        } finally {
            firstScope.cancel()
            secondScope.cancel()
            recoveryFile.parentFile.deleteRecursively()
        }
    }

    @Test
    fun stalePersistenceReconciliationKeepsLinkAndContinuesBlockingRetry() {
        val asset = GithubPoliciesAsset(42, "https://github.com/user-attachments/files/42/file.zip")
        val snapshotLink = "https://i.gkd.li/i/42"
        val recoveryFile = Files.createTempDirectory("gkd-upload-recovery").resolve("journal.json").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var uploaderCount = 0
        val state = GithubUploadState(
            scope = scope,
            onOpenCookieHelp = {},
            cookieFlowOverride = MutableStateFlow("cookie"),
            fileUploader = { _, _, _, onConfirmed -> uploaderCount += 1; onConfirmed(asset); asset },
            recoveryStore = GithubUploadRecoveryStore(recoveryFile) {},
        )
        val item = GithubUploadItem(
            label = "snapshot",
            getFile = { File("unused.zip") },
            releaseFile = {},
            onSuccessResult = { false },
            reconcileConfirmedAsset = { false },
            persistenceKey = "snapshot:" + "c".repeat(64),
            showHref = { snapshotLink },
        )

        try {
            runBlocking {
                assertEquals(true, state.startTask(item))
                val initial = withTimeout(5_000) {
                    state.statusFlow.filterIsInstance<GithubUploadStatus.Finished>().first()
                }
                state.reconcilePersistenceFailure(initial.persistenceFailures.single())
                val stale = withTimeout(5_000) {
                    state.statusFlow.filterIsInstance<GithubUploadStatus.Finished>().first {
                        !it.reconciliationInProgress && it.persistenceFailures.singleOrNull()?.reconcile == null
                    }
                }
                assertEquals(listOf(snapshotLink), stale.links)
                assertEquals(true, stale.persistenceFailures.single().message.contains("快照已更改或已不存在"))

                state.closeUploadStatus()
                assertEquals(true, state.startTask(item))
                val blocked = withTimeout(5_000) {
                    state.statusFlow.filterIsInstance<GithubUploadStatus.Finished>().first()
                }
                assertEquals(listOf(snapshotLink), blocked.links)
                assertEquals(1, uploaderCount)
                assertNull(blocked.persistenceFailures.single().reconcile)
            }
        } finally {
            scope.cancel()
            recoveryFile.parentFile.deleteRecursively()
        }
    }

    @Test
    fun unreadableRecoveryJournalBlocksUploadAndReportsUnavailableLink() {
        val recoveryDirectory = Files.createTempDirectory("gkd-upload-recovery").toFile()
        val recoveryFile = recoveryDirectory.resolve("journal.json").apply { writeText("not valid json") }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var uploaderCount = 0
        val state = GithubUploadState(
            scope = scope,
            onOpenCookieHelp = {},
            cookieFlowOverride = MutableStateFlow("cookie"),
            fileUploader = { _, _, _, onConfirmed -> val asset = GithubPoliciesAsset(42, "https://github.com/user-attachments/files/42/file.zip"); onConfirmed(asset); asset },
            recoveryStore = GithubUploadRecoveryStore(recoveryFile) {},
        )
        val item = GithubUploadItem(
            label = "snapshot",
            getFile = { error("must not upload when recovery journal is unreadable") },
            releaseFile = {},
            persistenceKey = "snapshot:" + "d".repeat(64),
        )

        try {
            runBlocking {
                assertEquals(true, state.startTask(item))
                val finished = withTimeout(5_000) {
                    state.statusFlow.filterIsInstance<GithubUploadStatus.Finished>().first()
                }
                assertEquals(emptyList<String>(), finished.links)
                assertEquals(1, finished.persistenceFailures.size)
                assertEquals("", finished.persistenceFailures.single().link)
                assertEquals(true, finished.persistenceFailures.single().message.contains("已阻止重复上传"))
                assertEquals(0, uploaderCount)
            }
        } finally {
            scope.cancel()
            recoveryDirectory.deleteRecursively()
        }
    }

    @Test
    fun cancellationBeforeConfirmationRemainsUnchanged() {
        val cancellation = CancellationException("cancelled before confirmation")
        val server = FakeGithubUploadServer(storageFailure = cancellation)

        val thrown = assertThrows(CancellationException::class.java) {
            uploadSuccessfully(server)
        }

        assertEquals(cancellation.message, thrown.message)
        assertNull(thrown.githubUploadConfirmedAssetOrNull())
        assertEquals(listOf(POLICIES, STORAGE), server.requests)
    }

    private fun uploadFailure(server: FakeGithubUploadServer, file: File): GithubUploadHttpException =
        assertThrows(GithubUploadHttpException::class.java) {
            runBlocking { Github.uploadFileToGithub("cookie", file, {}, server.client) }
        }

    private fun uploadSuccessfully(server: FakeGithubUploadServer) =
        withUploadFile { file ->
            runBlocking { Github.uploadFileToGithub("cookie", file, {}, server.client) }
        }

    private fun <T> withUploadFile(block: (File) -> T): T {
        val file = Files.createTempFile("gkd-upload", ".zip").toFile()
        try {
            file.writeBytes(byteArrayOf(1, 2, 3))
            return block(file)
        } finally {
            file.delete()
        }
    }

    private data class GraphqlReply(
        val body: String = "{}",
        val status: HttpStatusCode = HttpStatusCode.OK,
        val failure: Exception? = null,
    )

    private class FakeGithubUploadServer(
        private val policiesStatus: HttpStatusCode = HttpStatusCode.Created,
        private val storageStatus: HttpStatusCode = HttpStatusCode.NoContent,
        private val storageFailure: Exception? = null,
        private val confirmStatus: HttpStatusCode = HttpStatusCode.OK,
        private val graphqlReplies: List<GraphqlReply> = listOf(
            GraphqlReply(COMMENT_BODY),
            GraphqlReply(UNSUBSCRIBE_BODY),
            GraphqlReply(DELETE_BODY),
        ),
        private val onGraphqlRequest: (Int) -> Unit = {},
    ) {
        val requests = mutableListOf<String>()
        private var graphqlResponseIndex = 0

        val client = HttpClient(MockEngine { request ->
            val target = "${request.method.value} ${request.url.host}${request.url.encodedPath}"
            requests += target
            when (target) {
                POLICIES -> respond(POLICIES_BODY, policiesStatus, JSON_HEADERS)
                STORAGE -> {
                    storageFailure?.let { throw it }
                    respond("", storageStatus)
                }
                CONFIRM -> respond("{}", confirmStatus, JSON_HEADERS)
                GRAPHQL -> {
                    val requestIndex = graphqlResponseIndex++
                    onGraphqlRequest(requestIndex)
                    val reply = graphqlReplies.getOrNull(requestIndex)
                        ?: error("Unexpected GraphQL response")
                    reply.failure?.let { throw it }
                    respond(reply.body, reply.status, JSON_HEADERS)
                }
                else -> error("Unexpected request $target")
            }
        }) {
            install(ContentNegotiation) {
                json(json, ContentType.Any)
            }
        }
    }

    private companion object {
        const val POLICIES = "POST github.com/upload/policies/assets"
        const val STORAGE = "POST uploads.example.test/storage"
        const val CONFIRM = "PUT github.com/upload/assets/42"
        const val GRAPHQL = "POST github.com/_graphql"
        const val COMMENT_BODY = """{"data":{"addComment":{"timelineEdge":{"node":{"id":"IC_1"}}}}}"""
        const val UNSUBSCRIBE_BODY = """{"data":{"updateIssueSubscription":{}}}"""
        const val DELETE_BODY = """{"data":{"deleteIssueComment":{}}}"""
        val JSON_HEADERS = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
        val POLICIES_BODY = """
            {
              "upload_url": "https://uploads.example.test/storage",
              "asset_upload_url": "/upload/assets/42",
              "asset_upload_authenticity_token": "token",
              "asset": { "id": 42, "href": "https://github.com/user-attachments/files/42/file.zip" },
              "form": { "key": "uploads/42/file.zip" }
            }
        """.trimIndent()
    }
}
