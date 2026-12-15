package li.gkd.app.priv

import li.gkd.app.permission.AndroidPermissions
import li.gkd.app.text.UiStrings

internal enum class PrivilegeGrantNotice { Connected, Partial }

/** Keep the codes separate from their translated labels. No backend string reaches the UI. */
private enum class GrantItem(val label: () -> String) {
    SecureSettings(UiStrings::permission_write_secure_settings),
    Notifications(UiStrings::permission_notifications),
    Overlay(UiStrings::permission_overlay),
    Accessibility(UiStrings::a11y_label),
    RestrictedSettings(UiStrings::permission_access_restricted_settings),
    ForegroundService(UiStrings::permission_special_foreground_service),
    InstalledApps(UiStrings::permission_query_apps),
    AppOps(UiStrings::permission_app_ops_stats),
    Storage(UiStrings::permission_external_storage),
    Network(UiStrings::permission_local_network),
    Other(UiStrings::permission_other),
}

private fun grantItems(failures: List<String>): Set<GrantItem> = failures.mapTo(sortedSetOf()) { failure ->
    when (failure.substringBefore(':')) {
        "WRITE_SECURE_SETTINGS", AndroidPermissions.WRITE_SECURE_SETTINGS -> GrantItem.SecureSettings
        "POST_NOTIFICATION", AndroidPermissions.POST_NOTIFICATIONS -> GrantItem.Notifications
        "SYSTEM_ALERT_WINDOW" -> GrantItem.Overlay
        "ACCESS_ACCESSIBILITY" -> GrantItem.Accessibility
        "ACCESS_RESTRICTED_SETTINGS" -> GrantItem.RestrictedSettings
        "FOREGROUND_SERVICE_SPECIAL_USE" -> GrantItem.ForegroundService
        AndroidPermissions.GET_INSTALLED_APPS -> GrantItem.InstalledApps
        AndroidPermissions.GET_APP_OPS_STATS -> GrantItem.AppOps
        in AndroidPermissions.legacyStorage -> GrantItem.Storage
        AndroidPermissions.ACCESS_LOCAL_NETWORK -> GrantItem.Network
        else -> GrantItem.Other
    }
}

internal fun grantFailuresMessage(failures: List<String>): String = UiStrings.privilege_service_connect_partial(
    grantItems(failures).joinToString(UiStrings.rule_stats_separator) { it.label() },
)

/** Main-thread state for one connection. Never pass backend diagnostics to a toast. */
internal class PrivilegeGrantFeedback {
    private var shown: Set<GrantItem> = emptySet()

    fun next(connected: Boolean, failures: List<String>, visible: Boolean): PrivilegeGrantNotice? {
        if (failures.isEmpty()) {
            shown = emptySet()
            return if (visible && connected) PrivilegeGrantNotice.Connected else null
        }
        if (!visible) return null
        val current = grantItems(failures)
        if (current == shown) return null
        shown = current
        return PrivilegeGrantNotice.Partial
    }
}
