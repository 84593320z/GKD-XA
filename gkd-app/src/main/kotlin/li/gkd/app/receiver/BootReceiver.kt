package li.gkd.app.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import li.gkd.app.platform.lifecycle.RuntimeStateSynchronizer
import li.gkd.app.priv.CrashRecovery

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED && !CrashRecovery.isRecoveryBlocked) {
            RuntimeStateSynchronizer.requestSync(loc = "boot")
        }
    }
}
