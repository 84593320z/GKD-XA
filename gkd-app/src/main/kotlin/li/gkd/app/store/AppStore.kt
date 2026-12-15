package li.gkd.app.store

import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import li.gkd.app.text.UiStrings
import li.gkd.app.app
import li.gkd.app.appScope
import li.gkd.app.data.settings.SettingsRepository
import li.gkd.app.data.settings.SettingsRestoreJournal
import li.gkd.app.data.settings.SettingsStore
import li.gkd.app.ui.component.effect.shouldEnableMiuixBlurByDefault
import li.gkd.app.priv.PrivilegeOwnerLifecycle
import li.gkd.app.util.AppListString
import li.gkd.app.util.FolderUtils
import li.gkd.app.util.ToastUtils.toast
import li.gkd.app.util.launchLogged
import li.gkd.db.Db
import java.io.File

object AppStore {
    private val recoveryMutex = Mutex()
    @Volatile private var recovered = false

    private fun syncDirectory(directory: File) {
        val fd = Os.open(directory.absolutePath, OsConstants.O_RDONLY, 0)
        try { Os.fsync(fd) } finally { Os.close(fd) }
    }

    /** Startup only. A failed replay keeps lazy access disabled and can be retried in-process. */
    internal suspend fun recoverInterruptedRestore() = recoveryMutex.withLock {
        if (!recovered) {
            SettingsRestoreJournal(FolderUtils.storeFolder, Db.settingsRestoreDao, ::syncDirectory).recover()
            recovered = true
        }
    }

    private val repository by lazy {
        check(recovered) { "Settings recovery must finish before loading the store" }
        SettingsRepository(
            storeFolder = FolderUtils.storeFolder,
            scope = appScope,
            defaultSettings = {
                SettingsStore(enableMiuixBlur = shouldEnableMiuixBlurByDefault(app))
            },
            defaultBlockMatchAppList = AppListString::getDefaultBlockList,
        )
    }

    fun initialize() {
        var configuredEnableAutomator = storeFlow.value.enableAutomator
        PrivilegeOwnerLifecycle.configure(configuredEnableAutomator)
        appScope.launchLogged(Dispatchers.IO) {
            storeFlow.collect { settings ->
                if (settings.enableAutomator != configuredEnableAutomator) {
                    configuredEnableAutomator = settings.enableAutomator
                    PrivilegeOwnerLifecycle.configure(configuredEnableAutomator)
                }
            }
        }
    }

    val storeFlow: StateFlow<SettingsStore>
        get() = repository.settings

    val actionCountFlow: StateFlow<Long>
        get() = repository.actionCount

    val blockMatchAppListFlow: StateFlow<Set<String>>
        get() = repository.blockMatchAppList

    val blockA11yAppListFlow: StateFlow<Set<String>>
        get() = repository.blockA11yAppList

    val actualBlockA11yAppList: Set<String>
        get() = if (storeFlow.value.blockA11yAppListFollowMatch) {
            blockMatchAppListFlow.value
        } else {
            blockA11yAppListFlow.value
        }

    val a11yScopeAppListFlow: StateFlow<Set<String>>
        get() = repository.a11yScopeAppList

    val actualA11yScopeAppList: Set<String>
        get() = if (storeFlow.value.useAutomation) {
            a11yScopeAppListFlow.value
        } else {
            emptySet()
        }

    fun checkAppBlockMatch(appId: String): Boolean {
        if (blockMatchAppListFlow.value.contains(appId)) {
            return true
        }
        if (storeFlow.value.enableBlockA11yAppList) {
            return actualBlockA11yAppList.contains(appId)
        }
        return false
    }

    fun updateSettings(transform: (SettingsStore) -> SettingsStore) =
        repository.updateSettings(transform)

    fun updateSettingsAndGet(transform: (SettingsStore) -> SettingsStore) =
        repository.updateSettingsAndGet(transform)

    internal fun tryUpdateAiProviders(transform: (SettingsStore) -> SettingsStore) =
        repository.tryUpdateAiProviders(transform)

    fun incrementActionCount() = repository.incrementActionCount()

    fun updateBlockMatchAppList(transform: (Set<String>) -> Set<String>) =
        repository.updateBlockMatchAppList(transform)

    fun replaceBlockMatchAppList(value: Set<String>) = repository.replaceBlockMatchAppList(value)

    fun updateBlockA11yAppList(transform: (Set<String>) -> Set<String>) =
        repository.updateBlockA11yAppList(transform)

    fun replaceBlockA11yAppList(value: Set<String>) = repository.replaceBlockA11yAppList(value)

    fun updateA11yScopeAppList(transform: (Set<String>) -> Set<String>) =
        repository.updateA11yScopeAppList(transform)

    fun replaceA11yScopeAppList(value: Set<String>) = repository.replaceA11yScopeAppList(value)

    val backupFilenames: Set<String>
        get() = repository.backupFilenames

    fun exportBackupEntries(): Map<String, String> = repository.exportBackupEntries()

    internal suspend fun <T> withBackupRestore(
        entries: () -> Map<String, String>,
        block: suspend (record: suspend () -> Unit) -> T,
    ): T = repository.withBackupRestore(Db.settingsRestoreDao, ::syncDirectory, entries, block)

    fun toggleEnableMatch() {
        if (storeFlow.value.enableMatch) {
            toast(UiStrings.rule_matching_pause)
        } else {
            toast(UiStrings.rule_matching_enable)
        }
        updateSettings { it.copy(enableMatch = !it.enableMatch) }
    }

    fun updateEnableAutomator(value: Boolean) {
        if (value == storeFlow.value.enableAutomator) return
        updateSettings { it.copy(enableAutomator = value) }
    }

    fun updateAutomatorMode(value: Int) {
        // 只改模式、不顺带关 enableAutomator（对齐上游 c95137c2）：以前选模式会把总开关
        // 一起清掉，但 applyAutomatorMode 的 requestSync 又会按新模式把服务拉起来，
        // 结果服务在跑、enableAutomator 却是 false——fixRestartAutomatorService 的门、
        // 特权 owner 死亡重连、StatusService 的拦截逻辑都看着这个标志，会集体失效。
        updateSettings {
            it.copy(automatorMode = value)
        }
    }
}
