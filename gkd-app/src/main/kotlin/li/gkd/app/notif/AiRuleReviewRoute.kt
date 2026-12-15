package li.gkd.app.notif

import android.net.Uri
import li.gkd.app.feature.subscription.SubsAppGroupListRoute
import li.gkd.db.LOCAL_SUBS_ID

/** Parses the credential-free internal review target used by AI-rule notifications. */
internal fun aiRuleReviewRoute(uri: Uri): SubsAppGroupListRoute? {
    if (uri.scheme != "gkd" || uri.host != "rules" || uri.path != "/review") return null
    if (uri.queryParameterNames != setOf("appId", "groupKey")) return null
    if (uri.getQueryParameters("appId").size != 1 || uri.getQueryParameters("groupKey").size != 1) return null

    val appId = uri.getQueryParameter("appId")?.takeIf { it.isNotBlank() } ?: return null
    val groupKey = uri.getQueryParameter("groupKey")?.toIntOrNull() ?: return null
    return SubsAppGroupListRoute(LOCAL_SUBS_ID, appId, groupKey)
}
