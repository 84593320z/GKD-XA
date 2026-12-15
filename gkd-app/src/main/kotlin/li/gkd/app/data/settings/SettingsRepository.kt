package li.gkd.app.data.settings

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import li.gkd.app.store.retryFileWrite
import li.gkd.app.store.writeTextAtomically
import li.gkd.app.text.UiStrings
import li.gkd.app.util.AppListString
import li.gkd.app.util.LogUtils
import li.gkd.app.util.json
import li.gkd.app.util.isValidAppId
import li.gkd.db.PendingSettingsRestore
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

internal fun decodeBackupAppList(text: String): Set<String> = text.lineSequence()
    .map(String::trim).filter { it.isNotEmpty() && !it.startsWith("#") }
    .onEach { require(it.isValidAppId()) { "Invalid application id in backup" } }.toSet()

private fun decodeSettingsStore(text: String, defaultSettings: () -> SettingsStore): SettingsStore {
    val root = json.parseToJsonElement(text).jsonObject
    val settings = json.decodeFromString<SettingsStore>(text).migrateAiProviders()
    val preference = when {
        "miuixBlurPreference" in root -> settings.miuixBlurPreference
        "enableMiuixBlur" in root -> {
            // Legacy encodeDefaults=true wrote untouched `true` as well as explicit choices.
            // Intent for `true` is unknowable, so migrate it to AUTO; legacy `false` remains explicitly OFF.
            if (settings.enableMiuixBlur) MiuixBlurPreference.AUTO else MiuixBlurPreference.DISABLED
        }
        else -> MiuixBlurPreference.AUTO
    }
    val effectiveBlur = when (preference) {
        MiuixBlurPreference.AUTO -> defaultSettings().enableMiuixBlur
        MiuixBlurPreference.ENABLED -> true
        MiuixBlurPreference.DISABLED -> false
    }
    return settings.copy(miuixBlurPreference = preference, enableMiuixBlur = effectiveBlur)

}

private val restoreFilenames = setOf(
    "store.json", "action_count.txt", "block_match_app_list.txt", "block_a11y_app_list.txt",
    "a11y_scope_app_list.txt",
)

/**
 * Room is the commit decision. The only row contains the digest of a private, immutable manifest.
 * Nothing in this directory is needed for rollback: no live file changes before the transaction.
 * A single slot is protected by the repository restore mutex, or by the startup gate on restart.
 */
internal class SettingsRestoreJournal(
    private val store: File,
    private val dao: PendingSettingsRestore.RestoreDao,
    private val syncDirectory: (File) -> Unit,
) {
    @Serializable
    private data class Image(val present: Boolean, val sha256: String?)

    @Serializable
    private data class Entry(val name: String, val before: Image, val after: Image)

    @Serializable
    private data class Manifest(val version: Int, val token: String, val files: List<Entry>)

    private val stage = store.resolve(".settings-restore")
    private val manifest = stage.resolve("manifest.json")
    private val hashPattern = Regex("[0-9a-f]{64}")

    suspend fun pending() = dao.pending()

    /** Called by the owner of the subscription transaction, inside that transaction. */
    suspend fun record(marker: PendingSettingsRestore) = dao.insert(marker)

    suspend fun recover() {
        pending()?.let { publish(it) }
        discardAfterCommit()
    }

    fun stage(values: Map<String, String>): PendingSettingsRestore {
        require(values.isNotEmpty() && restoreFilenames.containsAll(values.keys))
        requireStore()
        Files.createDirectory(stage.toPath())
        val entries = values.map { (name, text) ->
            val live = store.resolve(name)
            val before = if (Files.notExists(live.toPath(), NOFOLLOW_LINKS)) {
                Image(false, null)
            } else {
                val copy = stage.resolve("before-$name")
                durableCopy(live, copy)
                Image(true, digest(copy))
            }
            val after = stage.resolve("after-$name")
            durableWrite(after, text)
            Entry(name, before, Image(true, digest(after)))
        }
        val contents = Manifest(1, UUID.randomUUID().toString(), entries)
        durableWrite(manifest, Json.encodeToString(contents))
        syncDirectory(stage)
        syncDirectory(store)
        // store itself may have been created on first use.
        store.absoluteFile.parentFile?.let(syncDirectory)
        return PendingSettingsRestore(digest(manifest))
    }

    /** Validate *all* sources before replacing anything. Keep the sources intact until DELETE commits. */
    suspend fun publish(marker: PendingSettingsRestore) {
        requireStore()
        check(Files.isDirectory(stage.toPath(), NOFOLLOW_LINKS)) { "Missing settings restore stage" }
        requireRegular(manifest)
        check(marker.slot == 1 && hashPattern.matches(marker.manifest) &&
            manifest.length() in 1L..16_384L && digest(manifest) == marker.manifest) {
            "Invalid settings restore manifest"
        }
        val record = Json.decodeFromString<Manifest>(manifest.readText())
        check(record.version == 1 && UUID.fromString(record.token).toString() == record.token &&
            record.files.isNotEmpty() && record.files.map { it.name }.distinct().size == record.files.size &&
            record.files.all { it.name in restoreFilenames && it.after.present }) {
            "Invalid settings restore entries"
        }
        for (entry in record.files) {
            verify(stage.resolve("before-${entry.name}"), entry.before)
            verify(stage.resolve("after-${entry.name}"), entry.after)
        }
        // A crash may leave this file incomplete. Never open an existing link for writing.
        val temporary = stage.resolve("publish")
        for (entry in record.files) {
            Files.deleteIfExists(temporary.toPath())
            durableCopy(stage.resolve("after-${entry.name}"), temporary)
            verify(temporary, entry.after)
            Files.move(
                temporary.toPath(), store.resolve(entry.name).toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
            )
        }
        syncDirectory(stage)
        syncDirectory(store)
        record.files.forEach { verify(store.resolve(it.name), it.after) }
        check(dao.finish(marker.manifest) == 1) { "Settings restore marker changed" }
    }

    /** Only safe when the owner has established that no transaction references this stage. */
    fun discard() {
        requireStore()
        if (Files.notExists(stage.toPath(), NOFOLLOW_LINKS)) return
        check(Files.isDirectory(stage.toPath(), NOFOLLOW_LINKS)) { "Invalid settings restore directory" }
        val files = stage.listFiles() ?: throw IOException("Cannot list settings restore directory")
        for (file in files) {
            requireRegular(file)
            Files.delete(file.toPath())
        }
        Files.delete(stage.toPath())
        syncDirectory(store)
    }

    // A missing marker means the live files are authoritative. A cleanup error must not report
    // an already completed import as failed. A new import still requires a clean stage.
    fun discardAfterCommit() {
        try {
            discard()
        } catch (error: Exception) {
            runCatching { LogUtils.d("下次启动或导入时清理设置恢复日志", error.javaClass.simpleName) }
        }
    }

    private fun requireStore() {
        if (!Files.isDirectory(store.toPath(), NOFOLLOW_LINKS)) throw IOException("Invalid settings directory")
    }

    private fun requireRegular(file: File) {
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) throw IOException("Invalid settings restore file")
    }

    private fun verify(file: File, image: Image) {
        check(if (image.present) {
            image.sha256 != null && hashPattern.matches(image.sha256) && digest(file) == image.sha256
        } else {
            image.sha256 == null && Files.notExists(file.toPath(), NOFOLLOW_LINKS)
        }) { "Settings restore file hash mismatch" }
    }

    private fun digest(file: File): String {
        requireRegular(file)
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().toHexString()
    }

    private fun durableCopy(source: File, destination: File) {
        requireRegular(source)
        source.inputStream().use { input ->
            destination.outputStream().use { output ->
                input.copyTo(output)
                output.fd.sync()
            }
        }
    }

    private fun durableWrite(file: File, text: String) {
        file.outputStream().use {
            it.write(text.encodeToByteArray())
            it.fd.sync()
        }
    }
}

internal class SettingsWriteGate {
    var recoveryRequired = false
    fun checkWritable() = check(!recoveryRequired) { "Settings restore requires recovery" }
}

internal class PreparedValueRestore(
    val filename: String,
    val encoded: String,
    val begin: () -> Unit,
    val finish: (committed: Boolean) -> Unit,
    val awaitPersistence: suspend () -> Unit,
)

internal class PersistedValue<T>(
    val filename: String,
    file: File,
    private val decode: (String?) -> T,
    private val encode: (T) -> String,
    scope: CoroutineScope,
    private val stateLock: SettingsWriteGate,
    private val decodeRestore: (String) -> T = { decode(it) },
) {
    private data class WriteRequest<T>(
        val version: Long,
        val value: T,
    )

    private data class WriteResult(
        val version: Long,
        val error: Throwable?,
    )

    private val mutableState = MutableStateFlow(
        decode(file.takeIf { it.exists() }?.readText())
    )
    val state: StateFlow<T>
        field = mutableState

    private val writeRequests = Channel<WriteRequest<T>>(Channel.CONFLATED)
    private val writeResult = MutableStateFlow(WriteResult(version = 0, error = null))
    private var currentVersion = 0L
    private class ImportState<T>(var value: T, var edited: Boolean = false)
    private var importing: ImportState<T>? = null

    init {
        scope.launch(Dispatchers.IO) {
            for (request in writeRequests) {
                val result = try {
                    retryFileWrite { writeTextAtomically(file, encode(request.value)) }
                    WriteResult(request.version, null)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    WriteResult(request.version, e)
                }
                writeResult.value = result
                result.error?.let { error ->
                    runCatching { LogUtils.d("设置写入失败: $filename", error) }
                }
            }
        }
    }

    fun encodeCurrent(): String = encode(state.value)

    fun prepareRestore(text: String): PreparedValueRestore {
        // Restore validation must never invoke startup recovery on the live file.
        val restored = decodeRestore(text)
        return PreparedValueRestore(
            filename = filename,
            encoded = encode(restored),
            begin = {
                check(importing == null) { "设置恢复已在进行: $filename" }
                importing = ImportState(restored)
            },
            finish = { committed ->
                val pending = checkNotNull(importing)
                importing = null
                if (committed) mutableState.value = pending.value
                if (pending.edited) enqueue(mutableState.value)
            },
            awaitPersistence = ::awaitPersistence,
        )
    }

    fun replace(value: T) {
        update { value }
    }

    fun update(transform: (T) -> T): T = updateWithSnapshots(transform).second

    /** Returns snapshots from the visible store, excluding any uncommitted restore shadow. */
    fun updateWithSnapshots(transform: (T) -> T): Pair<T, T> =
        synchronized(stateLock) { applyUpdateLocked(transform) }

    /** An edit tied to a visible target must not be replayed on an incoming store. */
    fun updateUnlessRestoring(transform: (T) -> T): Pair<T, T>? = synchronized(stateLock) {
        if (importing != null || stateLock.recoveryRequired) null else applyUpdateLocked(transform)
    }

    private fun applyUpdateLocked(transform: (T) -> T): Pair<T, T> {
        stateLock.checkWritable()
        val before = mutableState.value
        val value = transform(before)
        // Apply edits to both outcomes, but stop the file writer until the commit is resolved.
        val pending = importing
        if (pending != null) {
            pending.value = transform(pending.value)
            pending.edited = true
        }
        mutableState.value = value
        if (pending == null) enqueue(mutableState.value)
        return before to value
    }

    suspend fun awaitPersistence() {
        val targetVersion = synchronized(stateLock) { currentVersion }
        val result = writeResult.first { it.version >= targetVersion }
        result.error?.let { throw IOException(UiStrings.settings_write_failed(filename), it) }
    }

    private fun enqueue(value: T) {
        currentVersion += 1
        val request = WriteRequest(currentVersion, value)
        check(writeRequests.trySend(request).isSuccess) { "设置写入队列已关闭: $filename" }
    }
}

/**
 * 解析不了的文件先改名留档，再回落默认值。写盘本身是原子的（.tmp + fd.sync + ATOMIC_MOVE），
 * 所以走到这里基本是字段类型变更、未知 key 或人工改坏；不留档的话下一次写入就直接覆盖掉用户
 * 原来的配置，再想救回来就没有机会了，而且原来连一行日志都没有。
 */
private fun archiveUnreadable(file: File) {
    if (!file.exists()) return
    val target = File(file.parentFile, "${file.name}.corrupt-${System.currentTimeMillis()}")
    runCatching {
        Files.move(file.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }.onSuccess {
        LogUtils.d("设置文件解析失败，已改名留档: ${target.name}")
    }.onFailure {
        LogUtils.d("设置文件解析失败，且留档也没成功", it)
    }
}

class SettingsRepository(
    private val storeFolder: File,
    scope: CoroutineScope,
    defaultSettings: () -> SettingsStore,
    defaultBlockMatchAppList: () -> Set<String>,
) {
    private val defaultSettingsFactory = defaultSettings
    private val restoreMutex = Mutex()
    private val stateLock = SettingsWriteGate()

    private val settingsValue = PersistedValue(
        filename = "store.json",
        file = storeFolder.resolve("store.json"),
        decode = { text ->
            text?.let {
                runCatching { decodeSettingsStore(it, defaultSettings) }.getOrNull() ?: run {
                    archiveUnreadable(storeFolder.resolve("store.json"))
                    defaultSettings()
                }
            } ?: defaultSettings()
        },
        encode = { json.encodeToString(it) },
        decodeRestore = { decodeSettingsStore(it, defaultSettings) },
        scope = scope,
        stateLock = stateLock,
    )
    private val actionCountValue = PersistedValue(
        filename = "action_count.txt",
        file = storeFolder.resolve("action_count.txt"),
        decode = { it?.toLongOrNull() ?: 0L },
        encode = { it.toString() },
        decodeRestore = { text ->
            requireNotNull(text.trim().toLongOrNull()?.takeIf { it >= 0 }) {
                "Invalid action_count.txt in backup"
            }
        },
        scope = scope,
        stateLock = stateLock,
    )
    private val blockMatchAppListValue = PersistedValue(
        filename = "block_match_app_list.txt",
        file = storeFolder.resolve("block_match_app_list.txt"),
        decode = { it?.let(AppListString::decode) ?: defaultBlockMatchAppList() },
        encode = AppListString::encode,
        decodeRestore = ::decodeBackupAppList,
        scope = scope,
        stateLock = stateLock,
    )
    private val blockA11yAppListValue = PersistedValue(
        filename = "block_a11y_app_list.txt",
        file = storeFolder.resolve("block_a11y_app_list.txt"),
        decode = { it?.let(AppListString::decode) ?: emptySet() },
        encode = AppListString::encode,
        decodeRestore = ::decodeBackupAppList,
        scope = scope,
        stateLock = stateLock,
    )
    private val a11yScopeAppListValue = PersistedValue(
        filename = "a11y_scope_app_list.txt",
        file = storeFolder.resolve("a11y_scope_app_list.txt"),
        decode = { it?.let(AppListString::decode) ?: setOf("com.tencent.mm") },
        encode = AppListString::encode,
        decodeRestore = ::decodeBackupAppList,
        scope = scope,
        stateLock = stateLock,
    )

    val settings: StateFlow<SettingsStore> = settingsValue.state
    val actionCount: StateFlow<Long> = actionCountValue.state
    val blockMatchAppList: StateFlow<Set<String>> = blockMatchAppListValue.state
    val blockA11yAppList: StateFlow<Set<String>> = blockA11yAppListValue.state
    val a11yScopeAppList: StateFlow<Set<String>> = a11yScopeAppListValue.state

    val backupFilenames: Set<String> get() = restoreFilenames.toSet()

    /**
     * Updates memory and enqueues persistence.
     * The transform must be pure: a concurrent backup restore may evaluate it twice.
     */
    fun updateSettings(transform: (SettingsStore) -> SettingsStore) {
        updateSettingsAndGet(transform)
    }

    /** Returns the visible outcome under the write gate, never a pending restore. */
    fun updateSettingsAndGet(transform: (SettingsStore) -> SettingsStore): SettingsStore {
        return updateSettingsWithSnapshots(transform).second
    }

    /** Visible before/after snapshots, taken inside the same state lock as the write. */
    internal fun updateSettingsWithSnapshots(
        transform: (SettingsStore) -> SettingsStore,
    ): Pair<SettingsStore, SettingsStore> {
        val automaticBlurDefault = defaultSettingsFactory().enableMiuixBlur
        return settingsValue.updateWithSnapshots { current ->
            normalizeSettings(current, transform(current), automaticBlurDefault)
        }
    }

    /** Provider IDs can refer to different connections in the incoming and visible stores. */
    internal fun tryUpdateAiProviders(
        transform: (SettingsStore) -> SettingsStore,
    ): Pair<SettingsStore, SettingsStore>? {
        val automaticBlurDefault = defaultSettingsFactory().enableMiuixBlur
        return settingsValue.updateUnlessRestoring { current ->
            normalizeSettings(current, transform(current), automaticBlurDefault)
        }
    }

    private fun normalizeSettings(
        current: SettingsStore,
        requested: SettingsStore,
        automaticBlurDefault: Boolean,
    ): SettingsStore {
        val preference = when {
            requested.miuixBlurPreference != current.miuixBlurPreference -> requested.miuixBlurPreference
            requested.enableMiuixBlur != current.enableMiuixBlur ->
                if (requested.enableMiuixBlur) MiuixBlurPreference.ENABLED else MiuixBlurPreference.DISABLED
            else -> current.miuixBlurPreference
        }
        val effectiveBlur = when (preference) {
            MiuixBlurPreference.AUTO -> automaticBlurDefault
            MiuixBlurPreference.ENABLED -> true
            MiuixBlurPreference.DISABLED -> false
        }
        return requested.copy(miuixBlurPreference = preference, enableMiuixBlur = effectiveBlur)
    }

    fun incrementActionCount() = actionCountValue.update { it + 1 }

    fun updateBlockMatchAppList(transform: (Set<String>) -> Set<String>) =
        blockMatchAppListValue.update(transform)

    fun replaceBlockMatchAppList(value: Set<String>) = blockMatchAppListValue.replace(value)

    fun updateBlockA11yAppList(transform: (Set<String>) -> Set<String>) =
        blockA11yAppListValue.update(transform)

    fun replaceBlockA11yAppList(value: Set<String>) = blockA11yAppListValue.replace(value)

    fun updateA11yScopeAppList(transform: (Set<String>) -> Set<String>) =
        a11yScopeAppListValue.update(transform)

    fun replaceA11yScopeAppList(value: Set<String>) = a11yScopeAppListValue.replace(value)

    fun exportBackupEntries(): Map<String, String> = synchronized(stateLock) {
        stateLock.checkWritable()
        mapOf(
            settingsValue.filename to settingsValue.encodeCurrent(),
            actionCountValue.filename to actionCountValue.encodeCurrent(),
            blockMatchAppListValue.filename to blockMatchAppListValue.encodeCurrent(),
            blockA11yAppListValue.filename to blockA11yAppListValue.encodeCurrent(),
            a11yScopeAppListValue.filename to a11yScopeAppListValue.encodeCurrent(),
        )
    }

    /**
     * [block] owns the outermost Room transaction and must call its argument inside it. A callback
     * failure alone cannot distinguish rollback from failure after COMMIT. Read the durable decision
     * after the transaction exits, even on cancellation. Never compensate a committed restore.
     */
    internal suspend fun <T> withBackupRestore(
        dao: PendingSettingsRestore.RestoreDao,
        syncDirectory: (File) -> Unit,
        entries: () -> Map<String, String>,
        block: suspend (record: suspend () -> Unit) -> T,
    ): T = restoreMutex.withLock {
        synchronized(stateLock) { stateLock.checkWritable() }
        val journal = SettingsRestoreJournal(storeFolder, dao, syncDirectory)
        if (journal.pending() != null) {
            synchronized(stateLock) { stateLock.recoveryRequired = true }
            error("Unresolved settings restore")
        }
        journal.discard()
        // Select retained local fields and start tracking subsequent edits in one critical section.
        val restores = synchronized(stateLock) {
            val selected = entries()
            require(restoreFilenames.containsAll(selected.keys)) { "Unknown backup settings file" }
            listOf(
                settingsValue, actionCountValue, blockMatchAppListValue,
                blockA11yAppListValue, a11yScopeAppListValue,
            ).mapNotNull { value ->
                selected[value.filename]?.let(value::prepareRestore)
            }.also { prepared -> prepared.forEach { it.begin() } }
        }
        if (restores.isEmpty()) return@withLock block { }

        var staged: PendingSettingsRestore? = null
        val outcome = runCatching {
            // New edits on these files are held in memory. Drain pre-existing asynchronous writes.
            restores.forEach { it.awaitPersistence() }
            val marker = journal.stage(restores.associate { it.filename to it.encoded })
            staged = marker
            block { journal.record(marker) }
        }
        withContext(NonCancellable) {
            val committed = try {
                val pending = staged?.let { journal.pending() }
                if (pending != null) {
                    check(pending == staged) { "Unexpected settings restore marker" }
                    journal.publish(pending)
                }
                pending != null
            } catch (error: Throwable) {
                // Never let a stale writer overwrite a partially published file or discard evidence.
                synchronized(stateLock) { stateLock.recoveryRequired = true }
                outcome.exceptionOrNull()?.let(error::addSuppressed)
                throw error
            }
            // Separate StateFlows and live files publish one by one. Writers and backup snapshots
            // are serialized; independent readers may see a short mixed view after Room commits.
            synchronized(stateLock) { restores.forEach { it.finish(committed) } }
            journal.discardAfterCommit()
            // Commands received during the transaction use the normal async writer. Wait for
            // their attempt, but a later edit failure cannot roll back the durable import.
            restores.forEach { restore ->
                try {
                    restore.awaitPersistence()
                } catch (error: Exception) {
                    outcome.exceptionOrNull()?.addSuppressed(error)
                    // The writer logs the underlying error without any settings content.
                }
            }
            outcome.exceptionOrNull()?.let { throw it }
            check(committed) { "Settings restore transaction did not commit its marker" }
            outcome.getOrThrow()
        }
    }

}
