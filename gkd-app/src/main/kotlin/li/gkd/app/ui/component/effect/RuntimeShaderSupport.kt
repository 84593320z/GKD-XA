package li.gkd.app.ui.component.effect

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import li.gkd.app.data.settings.MiuixBlurPreference

// Keep Android-only AGSL support independent of Miuix blur internals.
internal data class RuntimeShaderDeviceState(
    val sdkInt: Int,
    val lowRamDevice: Boolean,
    val lowPerformanceDevice: Boolean,
    val powerSaveMode: Boolean,
)

internal fun shouldEnableMiuixBlurByDefault(state: RuntimeShaderDeviceState): Boolean =
    state.sdkInt >= Build.VERSION_CODES.TIRAMISU &&
        !state.lowRamDevice &&
        !state.lowPerformanceDevice &&
        !state.powerSaveMode

internal fun runtimeShaderDeviceState(context: Context): RuntimeShaderDeviceState {
    val mediaPerformanceClass = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        Build.VERSION.MEDIA_PERFORMANCE_CLASS
    } else {
        0
    }
    return RuntimeShaderDeviceState(
        sdkInt = Build.VERSION.SDK_INT,
        lowRamDevice = context.getSystemService(ActivityManager::class.java).isLowRamDevice,
        // A zero media performance class means unclassified, not a known low-performance device.
        lowPerformanceDevice = mediaPerformanceClass in 1 until Build.VERSION_CODES.TIRAMISU,
        powerSaveMode = context.getSystemService(PowerManager::class.java).isPowerSaveMode,
    )
}

internal fun shouldEnableMiuixBlurByDefault(context: Context): Boolean =
    shouldEnableMiuixBlurByDefault(runtimeShaderDeviceState(context))

internal fun shouldUseMiuixBlur(
    contentBlurEnabled: Boolean,
    preference: MiuixBlurPreference,
    state: RuntimeShaderDeviceState,
): Boolean =
    contentBlurEnabled && state.sdkInt >= Build.VERSION_CODES.TIRAMISU && when (preference) {
        MiuixBlurPreference.AUTO -> shouldEnableMiuixBlurByDefault(state)
        MiuixBlurPreference.ENABLED -> true
        MiuixBlurPreference.DISABLED -> false
    }

internal fun shouldUseMiuixBlur(
    contentBlurEnabled: Boolean,
    preference: MiuixBlurPreference,
    context: Context,
): Boolean = shouldUseMiuixBlur(contentBlurEnabled, preference, runtimeShaderDeviceState(context))

@Composable
internal fun rememberMiuixBlurEnabled(
    contentBlurEnabled: Boolean,
    preference: MiuixBlurPreference,
): Boolean {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val deviceState = remember(context) { mutableStateOf(runtimeShaderDeviceState(context)) }

    DisposableEffect(context, lifecycle) {
        val refreshDeviceState = { deviceState.value = runtimeShaderDeviceState(context) }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                refreshDeviceState()
            }
        }
        val filter = IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) refreshDeviceState()
        }
        lifecycle.addObserver(lifecycleObserver)
        refreshDeviceState()
        onDispose {
            lifecycle.removeObserver(lifecycleObserver)
            context.unregisterReceiver(receiver)
        }
    }

    return shouldUseMiuixBlur(contentBlurEnabled, preference, deviceState.value)
}

@ChecksSdkIntAtLeast(api = Build.VERSION_CODES.TIRAMISU)
internal fun isRuntimeShaderSupported(): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
