package li.gkd.app.entry

import android.content.pm.PackageManager
import androidx.core.net.toUri
import li.gkd.app.app
import li.gkd.app.util.extraCptName

class OpenTileActivity : EntryActivity() {
    override fun prepareIntent() {
        val qsTileCpt = intent?.extraCptName
        val uriValue = resolveTileUri(
            componentPackageName = qsTileCpt?.packageName,
            appPackageName = app.packageName,
            hasExistingIntentData = intent.data != null,
        ) {
            qsTileCpt?.let { component ->
                val serviceInfo = app.packageManager.getServiceInfo(component, PackageManager.GET_META_DATA)
                serviceInfo.metaData?.getString("QS_TILE_URI")
            }
        }
        if (uriValue != null) {
            intent.data = uriValue.toUri()
        }
    }
}

internal fun resolveTileUri(
    componentPackageName: String?,
    appPackageName: String,
    hasExistingIntentData: Boolean,
    lookupUri: () -> String?,
): String? {
    if (componentPackageName != appPackageName || hasExistingIntentData) return null
    return runCatching(lookupUri).getOrNull()
}
