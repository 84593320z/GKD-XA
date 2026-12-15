package li.gkd.app

import android.content.Intent
import android.graphics.Color
import android.content.Context
import android.os.Bundle
import android.webkit.MimeTypeMap
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import li.gkd.app.text.UiStrings
import li.gkd.app.platform.lifecycle.ResumedActivityRef
import li.gkd.app.platform.lifecycle.useMainActivityLifecycle
import li.gkd.app.platform.lifecycle.useLogLifecycle
import li.gkd.app.permission.PermissionRequests
import li.gkd.app.permission.PermissionStates
import li.gkd.app.service.StatusService
import li.gkd.app.service.updateTopTaskAppId
import li.gkd.app.store.AppStore.storeFlow
import li.gkd.app.ui.component.GkActionButton
import li.gkd.app.ui.share.ActivityImeController
import li.gkd.app.ui.share.ActivityResultRequests
import li.gkd.app.ui.share.isUiPermissionFailure
import li.gkd.app.ui.share.safeUiErrorLogSummary
import li.gkd.app.ui.app.AppRoot
import li.gkd.app.util.AndroidTarget
import li.gkd.app.util.LogUtils
import li.gkd.app.util.SystemDownloads
import li.gkd.app.util.applyPredictiveBackEnabled
import li.gkd.app.util.mapState
import li.gkd.app.util.ToastUtils.toast
import li.gkd.app.util.tryStartActivity
import java.io.File
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController


private const val INTERRUPTED_LAUNCH_INTENT_STATE = "li.gkd.app.MainActivity.interruptedLaunchIntent"

internal fun launchIntentFailureMessage(error: Throwable): String =
    if (isUiPermissionFailure(error)) UiStrings.launch_intent_permission_denied else UiStrings.launch_intent_failed

class MainActivity : ComponentActivity() {
    companion object {
        private val resumedActivity = ResumedActivityRef<MainActivity> {
            !it.isFinishing && !it.isDestroyed
        }

        fun currentResumedOrNull(): MainActivity? = resumedActivity.currentOrNull()

        suspend fun awaitCurrentResumed(): MainActivity = resumedActivity.await()
    }

    val mainVm by viewModels<MainViewModel>()
    val imeController = ActivityImeController(this)
    private val activityResultHost = ActivityResultRequests.Host(this)
    private val permissionRequestHost = PermissionRequests.Host(this)

    private var runtimeInitialized = false
    private var predictiveBackEnabledAtAttach = false
    private var interruptedLaunchIntent = false
    private val launchIntentDispatchViewModel by viewModels<LaunchIntentDispatchViewModel>()

    private fun initializeRuntime() {
        // Register only after storage and application runtime are ready. LifecycleRegistry
        // replays the current state, so foreground tracking remains balanced after a slow migration.
        useMainActivityLifecycle()
        useLogLifecycle()
        lifecycleScope.launch {
            storeFlow.mapState(lifecycleScope) { s -> s.excludeFromRecents }.collect {
                app.activityManager.appTasks.forEach { task ->
                    task.setExcludeFromRecents(it)
                }
            }
        }

        activityResultHost.bind(mainVm.activityResults)
        permissionRequestHost.bind(mainVm.permissionRequests)
        mainVm.registerCurrent()
        runtimeInitialized = true
        StatusService.autoStart()
        if (storeFlow.value.enableBlockA11yAppList) {
            updateTopTaskAppId(META.appId)
        }
        if (interruptedLaunchIntent) {
            toast(UiStrings.launch_intent_interrupted, forced = true)
            interruptedLaunchIntent = false
        }
        setContent {
            AppRoot()
            LaunchedEffect(Unit) {
                dispatchPendingLaunchIntent()
            }
        }
    }

    fun shareFile(file: File, title: String) {
        val uri = FileProvider.getUriForFile(
            app,
            "${app.packageName}.provider",
            file,
        )
        val intent = Intent(Intent.ACTION_SEND).apply {
            putExtra(Intent.EXTRA_STREAM, uri)
            type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        tryStartActivity(Intent.createChooser(intent, title))
    }

    suspend fun saveFileToDownloads(file: File): Boolean {
        if (!mainVm.permissionRequests.ensurePermissions(PermissionStates.writeExternalStorage)) {
            return false
        }
        val savedName = SystemDownloads.save(file) ?: return false
        toast(UiStrings.file_saved_to_downloads(savedName))
        return true
    }

    override fun attachBaseContext(newBase: Context) {
        if (AndroidTarget.TIRAMISU) {
            // Storage migration may still be running. Start with predictive back disabled.
            predictiveBackEnabledAtAttach = appRuntimeReady.isCompleted && storeFlow.value.enablePredictiveBack
            newBase.applyPredictiveBackEnabled(predictiveBackEnabledAtAttach)
        }
        super.attachBaseContext(newBase)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        enableEdgeToEdge()
        fixTransparentNavigationBar()
        super.onCreate(savedInstanceState)
        val restoredState = LaunchIntentDispatchState.restore(
            isRestored = savedInstanceState != null,
            originalLaunchIntent = intent,
        )
        restoredState.pendingIntents().forEach(::enqueueLaunchIntent)
        interruptedLaunchIntent = savedInstanceState?.getBoolean(INTERRUPTED_LAUNCH_INTENT_STATE) == true &&
            !launchIntentDispatchViewModel.hasOutstandingRequests()
        setIntent(Intent())
        addOnNewIntentListener { nextIntent ->
            enqueueLaunchIntent(nextIntent)
            setIntent(Intent())
            if (runtimeInitialized) {
                dispatchPendingLaunchIntent()
            }
        }
        setContent {
            val failure by appStartupFailure.collectAsState()
            val startupTheme = remember { ThemeController() }
            MiuixTheme(controller = startupTheme) {
                Surface(modifier = Modifier.fillMaxSize(), color = MiuixTheme.colorScheme.surface,
                    contentColor = MiuixTheme.colorScheme.onSurface) {
                    Column(
                        modifier = Modifier.padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        if (failure == null) {
                            CircularProgressIndicator()
                            Text(stringResource(R.string.startup_preparing))
                        } else {
                            Text(stringResource(R.string.startup_prepare_failed))
                            Text(stringResource(
                                if (failure?.let(::isUiPermissionFailure) == true) R.string.startup_access_denied
                                else R.string.startup_retry_hint,
                            ))
                            GkActionButton(emphasized = true, onClick = ::retryAppStartup) {
                                Text(stringResource(R.string.action_retry))
                            }
                        }
                    }
                }
            }
        }
        lifecycleScope.launch {
            appRuntimeReady.await()
            if (AndroidTarget.TIRAMISU && predictiveBackEnabledAtAttach != storeFlow.value.enablePredictiveBack) {
                // The next instance attaches with the saved preference and retains pending Intents in its ViewModel.
                recreate()
            } else {
                initializeRuntime()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumedActivity.onResume(this)
    }

    override fun onPause() {
        resumedActivity.onPause(this)
        super.onPause()
    }

    override fun onDestroy() {
        resumedActivity.onPause(this)
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // Save only a recovery hint; never serialize URI payloads or one-shot provenance tokens.
        outState.putBoolean(
            INTERRUPTED_LAUNCH_INTENT_STATE,
            interruptedLaunchIntent || launchIntentDispatchViewModel.hasOutstandingRequests(),
        )
    }

    private fun enqueueLaunchIntent(nextIntent: Intent) {
        if (!launchIntentDispatchViewModel.enqueue(nextIntent)) {
            toast(UiStrings.launch_intent_queue_full, forced = true)
        }
    }

    private fun dispatchPendingLaunchIntent() {
        launchIntentDispatchViewModel.dispatchPending(
            dispatch = mainVm::handleIntent,
            onFailure = { error ->
                LogUtils.d(safeUiErrorLogSummary(error))
                toast(launchIntentFailureMessage(error), forced = true)
            },
        )
    }

    private fun fixTransparentNavigationBar() {
        // 修复在浅色主题下导航栏背景不透明的问题
        if (AndroidTarget.Q) {
            window.isNavigationBarContrastEnforced = false
        } else {
            @Suppress("DEPRECATION")
            window.navigationBarColor = Color.TRANSPARENT
        }
    }
}
