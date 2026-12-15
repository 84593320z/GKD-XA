package li.gkd.app.permission

/**
 * 用于特权服务权限检查的 Android 权限名。
 */
object AndroidPermissions {
    const val ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
    const val DUMP = "android.permission.DUMP"
    const val GET_APP_OPS_STATS = "android.permission.GET_APP_OPS_STATS"
    const val GET_INSTALLED_APPS = "com.android.permission.GET_INSTALLED_APPS"
    const val GRANT_RUNTIME_PERMISSIONS = "android.permission.GRANT_RUNTIME_PERMISSIONS"
    const val INJECT_EVENTS = "android.permission.INJECT_EVENTS"
    const val MANAGE_APP_OPS_MODES = "android.permission.MANAGE_APP_OPS_MODES"
    const val POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"
    const val READ_EXTERNAL_STORAGE = "android.permission.READ_EXTERNAL_STORAGE"
    const val UPDATE_APP_OPS_STATS = "android.permission.UPDATE_APP_OPS_STATS"
    const val WRITE_EXTERNAL_STORAGE = "android.permission.WRITE_EXTERNAL_STORAGE"
    const val WRITE_SECURE_SETTINGS = "android.permission.WRITE_SECURE_SETTINGS"

    // On Android 8–9 a WRITE-only grant does not give the app a writable storage mount.
    internal val legacyStorage = listOf(READ_EXTERNAL_STORAGE, WRITE_EXTERNAL_STORAGE)
}
