package li.gkd.app.platform.lifecycle

/** Tracks a recovery prompt without clearing it during Activity recreation. */
internal class RecoveryPromptGate {
    private var prompted = false

    fun onActivityResumed(recoveryBlocked: Boolean): Boolean {
        if (!recoveryBlocked || prompted) return false
        prompted = true
        return true
    }

    /** Returns true when the Activity stopped normally and the visible prompt should be cleared. */
    fun onActivityStopped(isChangingConfigurations: Boolean): Boolean {
        if (isChangingConfigurations) return false
        prompted = false
        return true
    }
}
