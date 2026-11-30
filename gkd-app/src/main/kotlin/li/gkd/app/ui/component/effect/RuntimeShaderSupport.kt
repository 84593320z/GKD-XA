package li.gkd.app.ui.component.effect

import android.os.Build
import androidx.annotation.ChecksSdkIntAtLeast

// Keep Android-only AGSL support independent of Miuix blur internals.
@ChecksSdkIntAtLeast(api = Build.VERSION_CODES.TIRAMISU)
internal fun isRuntimeShaderSupported(): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
