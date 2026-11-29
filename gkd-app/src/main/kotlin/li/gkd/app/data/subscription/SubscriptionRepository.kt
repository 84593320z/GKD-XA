package li.gkd.app.data.subscription

import io.ktor.client.request.get
import java.io.IOException
import li.gkd.app.util.downloadTextBounded
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import li.gkd.app.text.UiStrings
import li.gkd.app.core.state.Loadable
import li.gkd.app.data.RawSubscription
import li.gkd.app.data.SubsVersion
import li.gkd.app.data.edit
import li.gkd.app.domain.rule.CategoryPolicy
import li.gkd.app.util.LogUtils
import li.gkd.app.util.MutexState
import li.gkd.app.util.logNetworkFailure
import li.gkd.app.util.client
import li.gkd.app.util.distinctByIfAny
import li.gkd.app.util.filterIfNotAll
import li.gkd.app.util.json
import li.gkd.db.Db
import li.gkd.db.LOCAL_SUBS_ID
import li.gkd.db.SubsItem
import li.songe.json5.decodeFromJson5String

object SubscriptionRepository {
    private val updateMutex = MutexState()

    val snapshotFlow: StateFlow<Loadable<SubscriptionSnapshot>>
        field = MutableStateFlow<Loadable<SubscriptionSnapshot>>(Loadable.Loading)
    val updating = updateMutex.state
    val isBusy: Boolean
        get() = updating.value

    suspend fun existingUpdateUrls(): Set<String> =
        Db.subsItemDao.queryAll().mapNotNullTo(mutableSetOf()) { it.updateUrl }

    suspend fun initialize() = withContext(Dispatchers.IO) {
        updateMutex.withStateLock {
            snapshotFlow.value = Loadable.Loading
            try {
                refreshRawSubscriptions(
                    items = Db.subsItemDao.queryAll(),
                    previous = SubscriptionSnapshot(),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                snapshotFlow.value = Loadable.Failure(sanitizeSubscriptionError(e))
                throw e
            }
        }
        ensureLocalSubscription()
    }

    private suspend fun ensureLocalSubscription() = withContext(Dispatchers.IO) {
        updateMutex.withStateLock {
            try {
                val items = Db.subsItemDao.queryAll()
                if (snapshotFlow.value !is Loadable.Ready) {
                    refreshRawSubscriptions(
                        items = items,
                        previous = SubscriptionSnapshot(),
                    )
                }
                if (items.any { it.id == LOCAL_SUBS_ID }) return@withStateLock
                val item = SubsItem(
                    id = LOCAL_SUBS_ID,
                    order = items.minByOrNull { it.order }?.order ?: 0,
                )
                if (SubscriptionFileStore.hasBody(LOCAL_SUBS_ID)) {
                    Db.subsItemDao.upsert(item)
                    refreshRawSubscriptions(listOf(item))
                } else {
                    saveLocked(
                        subscription = RawSubscription(
                            id = LOCAL_SUBS_ID,
                            name = UiStrings.subscription_local,
                            version = 0,
                        ),
                        initialItem = item,
                        mustBeNew = true,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (snapshotFlow.value !is Loadable.Ready) {
                    snapshotFlow.value = Loadable.Failure(sanitizeSubscriptionError(e))
                }
                throw e
            }
        }
    }

    suspend fun awaitSnapshot(): SubscriptionSnapshot {
        return when (val state = snapshotFlow.first { it !is Loadable.Loading }) {
            Loadable.Loading -> error(UiStrings.subscription_not_loaded)
            is Loadable.Failure -> throw state.cause
            is Loadable.Ready -> state.value
        }
    }

    /** Capture subscriptions under the same lock used by writes and restores. */
    suspend fun <T> withBackupSnapshot(block: suspend (SubscriptionSnapshot) -> T): T =
        withContext(Dispatchers.IO) {
            awaitSnapshot()
            updateMutex.withStateLock {
                val snapshot = snapshotFlow.value.value
                    ?: refreshRawSubscriptions(Db.subsItemDao.queryAll())
                block(snapshot)
            }
        }

    /**
     * Keeps backup file changes and compensation exclusive with subscription updates.
     * The block owns the combined database and file transaction via SubscriptionPersistence.
     */
    suspend fun <T> withBackupTransaction(
        subscriptions: List<RawSubscription>,
        block: suspend (List<RawSubscription>) -> T,
    ): li.gkd.app.data.backup.BackupCommitResult<T> = withContext(Dispatchers.IO) {
        updateMutex.withStateLock {
            val previous = snapshotFlow.value.value ?: refreshRawSubscriptions(Db.subsItemDao.queryAll())
            val prepared = subscriptions.map { prepareSubscription(it, previous) }
            // Waiting for an in-flight refresh remains cancellable; an accepted restore completes.
            withContext(NonCancellable) {
                val result = try {
                    block(prepared)
                } catch (error: Throwable) {
                    // Compensation can itself fail: publish what is actually readable from disk.
                    runCatching {
                        refreshRawSubscriptions(
                            items = Db.subsItemDao.queryAll(),
                            previous = SubscriptionSnapshot(),
                        )
                    }.exceptionOrNull()?.let(error::addSuppressed)
                    throw error
                }
                val refreshError = runCatching {
                    refreshRawSubscriptions(
                        items = Db.subsItemDao.queryAll(),
                        previous = SubscriptionSnapshot(),
                    )
                }.exceptionOrNull()
                if (refreshError != null) snapshotFlow.value = Loadable.Failure(sanitizeSubscriptionError(refreshError))
                li.gkd.app.data.backup.BackupCommitResult(result, refreshError)
            }
        }
    }

    suspend fun saveWithItem(
        subscription: RawSubscription,
        defaultItem: SubsItem,
    ) = withContext(Dispatchers.IO) {
        require(subscription.id == defaultItem.id) {
            UiStrings.subscription_item_id_mismatch(subscription.id, defaultItem.id)
        }
        updateMutex.withStateLock {
            try {
                saveLocked(subscription, initialItem = defaultItem)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setUpdateError(subscription.id, e)
                throw e
            }
        }
    }

    // Configuration commands share the subscription lock so an update cannot change
    // category membership between validating the displayed snapshot and writing.
    suspend fun <T> withSubscriptionSnapshot(
        expected: RawSubscription,
        action: suspend (RawSubscription) -> T,
    ): T = withSubscriptionSnapshots(listOf(expected)) { action(expected) }

    suspend fun <T> withSubscriptionSnapshots(
        expected: Collection<RawSubscription>,
        action: suspend () -> T,
    ): T = updateMutex.withStateLock {
        expected.forEach { subscription ->
            val current = requireSnapshot(subscription.id).subscriptions[subscription.id]
                ?: error(UiStrings.subscription_missing)
            check(current == subscription) { UiStrings.subscription_content_conflict }
        }
        action()
    }

    suspend fun saveCategory(
        expected: RawSubscription,
        categoryKey: Int?,
        name: String,
        description: String,
    ): Boolean = update(expected.id) { current ->
        check(current == expected) { UiStrings.subscription_preview_conflict }
        CategoryPolicy.previewEdit(current, categoryKey, name, description)
    }

    suspend fun deleteCategory(expected: RawSubscription, categoryKey: Int): Boolean =
        deleteCategories(expected, setOf(categoryKey))

    suspend fun deleteCategories(expected: RawSubscription, categoryKeys: Set<Int>): Boolean =
        update(expected.id) { current ->
            require(current.isLocal) { UiStrings.remote_category_delete_unsupported }
            check(current == expected) { UiStrings.subscription_content_conflict }
            current.edit {
                categoryKeys.forEach { categoryKey ->
                    check(removeCategory(categoryKey) != null) { UiStrings.category_missing }
                }
            }
        }

    suspend fun update(
        id: Long,
        transform: (RawSubscription) -> RawSubscription,
    ): Boolean = withContext(Dispatchers.IO) {
        var changed = false
        updateMutex.withStateLock {
            val snapshot = requireSnapshot(id)
            val current = snapshot.subscriptions[id]
                ?: throw (snapshot.loadErrors[id] ?: IllegalStateException(UiStrings.subscription_missing_id(id)))
            val next = transform(current)
            require(next.id == id) { UiStrings.subscription_id_immutable(id, next.id) }
            if (next == current) return@withStateLock
            try {
                saveLocked(next)
                changed = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setUpdateError(id, e)
                throw e
            }
        }
        changed
    }

    suspend fun delete(vararg subscriptionIds: Long): SubscriptionResult =
        withContext(Dispatchers.IO) {
            if (subscriptionIds.isEmpty()) return@withContext SubscriptionResult.Success()
            var result: SubscriptionResult = SubscriptionResult.Busy
            updateMutex.withStateLock {
                val deletion = try {
                    SubscriptionPersistence.delete(subscriptionIds)
                } catch (e: SubscriptionPersistence.DeleteException) {
                    result = SubscriptionResult.Failure(
                        reason = when (e.stage) {
                            SubscriptionPersistence.DeleteStage.File ->
                                SubscriptionResult.FailureReason.DeleteFile

                            SubscriptionPersistence.DeleteStage.Database ->
                                SubscriptionResult.FailureReason.DeleteData
                        },
                        detail = safeSubscriptionErrorMessage(e),
                        cause = sanitizeSubscriptionError(e),
                    )
                    return@withStateLock
                }
                if (deletion.count == 0) {
                    result = SubscriptionResult.Success()
                    return@withStateLock
                }
                val snapshot = snapshotFlow.value.value
                if (snapshot != null) {
                    snapshotFlow.value = Loadable.Ready(snapshot.copy(
                        subscriptions = snapshot.subscriptions - deletion.ids,
                        loadErrors = snapshot.loadErrors - deletion.ids,
                        updateErrors = snapshot.updateErrors - deletion.ids,
                    ))
                }
                LogUtils.d("deleteSubscription", deletion.ids)
                result = SubscriptionResult.Success(
                    kind = SubscriptionResult.SuccessKind.Deleted,
                    count = deletion.count,
                )
            }
            result
        }

    suspend fun addOrModifyRemote(
        url: String,
        oldItem: SubsItem? = null,
        onStage: suspend (SubscriptionAddStage) -> Unit = {},
    ): SubscriptionResult = withContext(Dispatchers.IO) {
        val validatedUrl = SubscriptionUrlPolicy.resolveUpdateUrl(url, null)
            ?: return@withContext SubscriptionResult.Failure(SubscriptionResult.FailureReason.InvalidUrl)

        fun failure(
            reason: SubscriptionResult.FailureReason,
            detail: String? = null,
            error: Exception? = null,
        ): SubscriptionResult.Failure {
            val safeError = error?.let(::sanitizeSubscriptionError)
            oldItem?.id?.let { setSanitizedUpdateError(it, safeError ?: IllegalStateException(reason.name)) }
            return SubscriptionResult.Failure(reason, detail ?: safeError?.message, safeError)
        }

        var result: SubscriptionResult = SubscriptionResult.Busy
        val acquired = updateMutex.tryWithStateLock {
            val items = Db.subsItemDao.queryAll()
            if (items.any { it.updateUrl == validatedUrl && it.id != oldItem?.id }) {
                result = failure(SubscriptionResult.FailureReason.DuplicateUrl)
                return@tryWithStateLock
            }
            onStage(SubscriptionAddStage.Downloading)
            val text = try {
                fetchSubscriptionText(validatedUrl, "订阅下载失败 subsId=${oldItem?.id ?: "new"}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                result = failure(SubscriptionResult.FailureReason.Download, error = e)
                return@tryWithStateLock
            }
            onStage(SubscriptionAddStage.Parsing)
            val subscription = try {
                RawSubscription.parse(text)
            } catch (e: Exception) {
                LogUtils.d("订阅解析失败 subsId=${oldItem?.id ?: "new"} error=${e::class.simpleName}")
                result = failure(SubscriptionResult.FailureReason.Parse, error = e)
                return@tryWithStateLock
            }
            onStage(SubscriptionAddStage.Checking)
            if (oldItem == null && items.any { it.id == subscription.id }) {
                result = failure(SubscriptionResult.FailureReason.AlreadyExists)
                return@tryWithStateLock
            }
            if (oldItem != null && oldItem.id != subscription.id) {
                result = failure(SubscriptionResult.FailureReason.IdMismatch)
                return@tryWithStateLock
            }
            if (subscription.id < 0) {
                result = failure(
                    reason = SubscriptionResult.FailureReason.InvalidId,
                    detail = subscription.id.toString(),
                )
                return@tryWithStateLock
            }
            try {
                onStage(SubscriptionAddStage.Saving)
                // 进入落盘阶段后不再响应取消，避免只写了一半
                withContext(NonCancellable) {
                    if (oldItem == null) {
                        val newItem = SubsItem(
                            id = subscription.id,
                            updateUrl = validatedUrl,
                            order = if (items.isEmpty()) 1 else items.maxOf { it.order } + 1,
                        )
                        saveLocked(subscription, newItem, mustBeNew = true)
                    } else {
                        saveLocked(subscription, urlEdit = SubscriptionPersistence.UrlEdit(oldItem, validatedUrl))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val safeError = sanitizeSubscriptionError(e)
                setSanitizedUpdateError(oldItem?.id ?: subscription.id, safeError)
                result = SubscriptionResult.Failure(
                    reason = SubscriptionResult.FailureReason.Save,
                    detail = safeError.message,
                    cause = safeError,
                )
                return@tryWithStateLock
            }
            result = SubscriptionResult.Success(
                if (oldItem == null) {
                    SubscriptionResult.SuccessKind.Added
                } else {
                    SubscriptionResult.SuccessKind.Modified
                },
            )
        }
        if (!acquired) return@withContext SubscriptionResult.Busy
        result
    }

    suspend fun refresh(): SubscriptionResult = withContext(Dispatchers.IO) {
        if (snapshotFlow.value is Loadable.Loading) {
            return@withContext SubscriptionResult.Busy
        }
        var result: SubscriptionResult = SubscriptionResult.Busy
        val acquired = updateMutex.tryWithStateLock {
            val items = try {
                Db.subsItemDao.queryAll()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (snapshotFlow.value !is Loadable.Ready) {
                    snapshotFlow.value = Loadable.Failure(sanitizeSubscriptionError(e))
                }
                throw e
            }
            val currentSnapshot = snapshotFlow.value.value
            val missingItems = if (currentSnapshot == null) {
                items
            } else {
                items.filter { item -> item.id !in currentSnapshot.subscriptions }
            }
            val snapshot = refreshRawSubscriptions(
                items = missingItems,
                previous = currentSnapshot ?: SubscriptionSnapshot(),
            )
            val entries = items.map { item ->
                SubsEntry(item, snapshot.subscriptions[item.id])
            }
            // Connectivity is determined by each bounded request.
            LogUtils.d("开始检测更新")
            var successCount = 0
            var failedCount = 0
            entries.filter { !it.subsItem.isLocal }.forEach { entry ->
                try {
                    val subscription = fetchUpdate(entry)
                    if (subscription != null) {
                        saveLocked(subscription)
                        successCount++
                    } else {
                        clearUpdateError(entry.subsItem.id)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failedCount++
                    setUpdateError(entry.subsItem.id, e)
                    LogUtils.d("检测更新失败 subsId=${entry.subsItem.id} error=${e::class.simpleName}")
                }
            }
            result = SubscriptionResult.Success(
                kind = SubscriptionResult.SuccessKind.Refreshed,
                count = successCount,
                failedCount = failedCount,
            )
            LogUtils.d("结束检测更新")
        }
        if (!acquired) return@withContext SubscriptionResult.Busy
        result
    }

    private suspend fun saveLocked(
        subscription: RawSubscription,
        initialItem: SubsItem? = null,
        mustBeNew: Boolean = false,
        urlEdit: SubscriptionPersistence.UrlEdit? = null,
    ) {
        val id = subscription.id
        val snapshot = snapshotFlow.value.value
            ?: refreshRawSubscriptions(
                items = Db.subsItemDao.queryAll(),
                previous = SubscriptionSnapshot(),
            )
        val nextSubscription = prepareSubscription(subscription, snapshot)
        SubscriptionPersistence.save(nextSubscription, initialItem, mustBeNew, urlEdit)
        snapshotFlow.value = Loadable.Ready(snapshot.copy(
            subscriptions = snapshot.subscriptions.toMutableMap().apply {
                set(id, nextSubscription)
            },
            loadErrors = snapshot.loadErrors.toMutableMap().apply { remove(id) },
            updateErrors = snapshot.updateErrors.toMutableMap().apply { remove(id) },
        ))
        LogUtils.d("更新订阅文件:id=$id,name=${nextSubscription.name}")
    }

    private fun prepareSubscription(
        subscription: RawSubscription,
        snapshot: SubscriptionSnapshot,
    ): RawSubscription = if (
        subscription.id < 0 && snapshot.subscriptions[subscription.id]?.version == subscription.version
    ) {
        subscription.copy(
            version = subscription.version + 1,
            apps = subscription.apps.filterIfNotAll { it.groups.isNotEmpty() }
                .distinctByIfAny { it.id },
        )
    } else {
        subscription
    }

    private fun load(id: Long): RawSubscription {
        return SubscriptionFileStore.load(id)
    }

    private fun refreshRawSubscriptions(
        items: List<SubsItem>,
        previous: SubscriptionSnapshot = snapshotFlow.value.value ?: SubscriptionSnapshot(),
    ): SubscriptionSnapshot {
        val subscriptions = previous.subscriptions.toMutableMap()
        val errors = previous.loadErrors.toMutableMap()
        items.forEach { item ->
            try {
                subscriptions[item.id] = load(item.id)
                errors.remove(item.id)
            } catch (e: Exception) {
                errors[item.id] = sanitizeSubscriptionError(e)
            }
        }
        val nextSnapshot = previous.copy(
            subscriptions = subscriptions,
            loadErrors = errors,
        )
        snapshotFlow.value = Loadable.Ready(nextSnapshot)
        return nextSnapshot
    }

    private fun clearUpdateError(id: Long) {
        val snapshot = snapshotFlow.value.value ?: return
        if (id !in snapshot.updateErrors) return
        snapshotFlow.value = Loadable.Ready(snapshot.copy(
            updateErrors = snapshot.updateErrors.toMutableMap().apply { remove(id) },
        ))
    }

    private fun setUpdateError(id: Long, error: Exception) {
        setSanitizedUpdateError(id, sanitizeSubscriptionError(error))
    }

    private fun setSanitizedUpdateError(id: Long, error: Exception) {
        val snapshot = snapshotFlow.value.value ?: return
        snapshotFlow.value = Loadable.Ready(snapshot.copy(
            updateErrors = snapshot.updateErrors.toMutableMap().apply { set(id, error) },
        ))
    }

    private fun requireSnapshot(id: Long): SubscriptionSnapshot {
        return when (val state = snapshotFlow.value) {
            Loadable.Loading -> error(UiStrings.subscription_not_loaded_id(id))
            is Loadable.Failure -> throw state.cause
            is Loadable.Ready -> state.value
        }
    }

    /** 远程订阅的统一下载口径（对齐上游 70f89350）：失败先按传输失败归纳记一行，再原样抛出。 */
    private suspend fun fetchSubscriptionText(url: String, operation: String): String {
        try {
            return client.downloadTextBounded(url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logNetworkFailure(operation, e)
            throw e
        }
    }

    private suspend fun fetchUpdate(entry: SubsEntry): RawSubscription? {
        val item = entry.subsItem
        val current = entry.subscription
        val itemUpdateUrl = item.updateUrl ?: return null
        if (item.id < 0) return null
        val checkUrl = entry.checkUpdateUrl
        if (checkUrl != null && current != null) {
            try {
                val version = json.decodeFromJson5String<SubsVersion>(
                    client.downloadTextBounded(checkUrl, maxBytes = 64 * 1024, timeoutMillis = 15_000),
                )
                if (version.id == current.id && version.version <= current.version) return null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logNetworkFailure("快速检测更新失败 subsId=${item.id}", e)
            }
        }
        val updateUrl = SubscriptionUrlPolicy.resolveRefreshUrl(itemUpdateUrl, current?.updateUrl)
            ?: throw IOException("订阅配置的更新 URL 无效")
        val text = try {
            fetchSubscriptionText(updateUrl, "订阅下载失败 subsId=${item.id}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw Exception(UiStrings.subscription_update_url_request_failed, e)
        }
        val subscription = try {
            RawSubscription.parse(text)
        } catch (e: Exception) {
            throw Exception(UiStrings.text_parse_failed, e)
        }
        if (subscription.id != item.id) {
            error(UiStrings.subscription_updated_id_mismatch(subscription.id, item.id))
        }
        if (current != null && subscription.version <= current.version) {
            LogUtils.d(
                UiStrings.subscription_version_mismatch(item.id),
                "${current.version} -> ${subscription.version}",
            )
            return null
        }
        return subscription
    }
}
