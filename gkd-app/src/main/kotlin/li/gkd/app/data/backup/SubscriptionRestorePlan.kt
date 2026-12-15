package li.gkd.app.data.backup

import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import li.gkd.app.data.RawSubscription
import li.gkd.app.data.subscription.SubscriptionUrlPolicy
import li.gkd.app.text.UiStrings
import li.gkd.app.util.json
import li.gkd.db.LOCAL_SUBS_ID
import li.gkd.db.SubsItem
import li.gkd.db.SubscriptionConfigSnapshot

internal data class SubscriptionRestorePlan(
    val database: SubscriptionConfigSnapshot,
    val subscriptions: List<RawSubscription>,
    val pendingRefreshItems: List<SubsItem>,
    val conflictingIds: Set<Long>,
    val skippedOrphanConfigs: Int,
)

/**
 * Import metadata, body and overrides together. Preserve everything already owned by the user,
 * except for the empty local subscription automatically created on a fresh installation.
 * Call while holding the subscription writer lock and reading the current config in its Room transaction.
 */
internal fun planSubscriptionRestore(
    database: SubscriptionConfigSnapshot,
    subscriptions: List<RawSubscription>,
    existing: SubscriptionConfigSnapshot,
    hasExistingBody: (Long) -> Boolean,
    readLocalPlaceholder: () -> String? = { null },
    localPlaceholderName: String = UiStrings.subscription_local,
): SubscriptionRestorePlan {
    val items = database.subsItems.associateBy { it.id }
    val itemIds = items.keys
    require(subscriptions.mapTo(mutableSetOf()) { it.id }.size == subscriptions.size && itemIds.size == database.subsItems.size) {
        UiStrings.backup_duplicate_subscription_id
    }
    // Older archives included a synthetic body. It needs the same recovery as an absent file.
    val bodies = subscriptions.filterNot { it.isRecoveryPlaceholderFor(items[it.id]) }
    val bodyIds = bodies.mapTo(mutableSetOf()) { it.id }
    val existingIds = existing.subsItems.mapTo(mutableSetOf()) { it.id }
    val overriddenIds = buildSet {
        existing.appConfigs.forEach { add(it.subsId) }
        existing.categoryConfigs.forEach { add(it.subsId) }
        existing.appGroupConfigs.forEach { add(it.subsId) }
        existing.globalGroupConfigs.forEach { add(it.subsId) }
    }
    val canReplaceLocal = LOCAL_SUBS_ID in bodyIds && LOCAL_SUBS_ID in itemIds &&
        LOCAL_SUBS_ID !in overriddenIds &&
        existing.subsItems.any {
            it.id == LOCAL_SUBS_ID && !it.enable && it.enableUpdate && it.updateUrl == null
        } && (!hasExistingBody(LOCAL_SUBS_ID) ||
            readLocalPlaceholder()?.let { isPristineLocalPlaceholder(it, localPlaceholderName) } == true)

    val conflictingIds = (bodyIds + itemIds).filterTo(mutableSetOf()) {
        !(it == LOCAL_SUBS_ID && canReplaceLocal) &&
            (it in existingIds || it in overriddenIds || hasExistingBody(it))
    }
    // Only an archived remote row with a usable configured URL can recover a missing body.
    val pendingRefresh = database.subsItems.mapNotNull { item ->
        if (item.id < 0 || item.id in bodyIds || item.id in conflictingIds) return@mapNotNull null
        val configuredUrl = item.updateUrl ?: return@mapNotNull null
        val url = SubscriptionUrlPolicy.resolveUpdateUrl(configuredUrl, null) ?: return@mapNotNull null
        item.copy(enable = false, updateUrl = url)
    }.associateBy { it.id }
    val importedIds = (bodyIds.intersect(itemIds) - conflictingIds) + pendingRefresh.keys
    val availableIds = existingIds + importedIds
    return SubscriptionRestorePlan(
        database = SubscriptionConfigSnapshot(
            subsItems = database.subsItems.filter { it.id in importedIds }.map { pendingRefresh[it.id] ?: it },
            appConfigs = database.appConfigs.filter { it.subsId in importedIds },
            categoryConfigs = database.categoryConfigs.filter { it.subsId in importedIds },
            appGroupConfigs = database.appGroupConfigs.filter { it.subsId in importedIds },
            globalGroupConfigs = database.globalGroupConfigs.filter { it.subsId in importedIds },
        ),
        subscriptions = bodies.filter { it.id in importedIds } + pendingRefresh.values.map { it.recoveryPlaceholder() },
        pendingRefreshItems = pendingRefresh.values.toList(),
        conflictingIds = conflictingIds,
        skippedOrphanConfigs = database.appConfigs.count { it.subsId !in availableIds } +
            database.categoryConfigs.count { it.subsId !in availableIds } +
            database.appGroupConfigs.count { it.subsId !in availableIds } +
            database.globalGroupConfigs.count { it.subsId !in availableIds },
    )
}

// A placeholder must be recognizable after a locale change and older than any normal version.
private const val RECOVERY_VERSION = Int.MIN_VALUE

internal fun RawSubscription.isRecoveryPlaceholderFor(item: SubsItem?): Boolean =
    id >= 0 && item != null && item.updateUrl != null && item.updateUrl == updateUrl &&
        (version == RECOVERY_VERSION || (version == -1 && name == "恢复后重新刷新订阅")) &&
        author == null && supportUri == null && checkUpdateUrl == null &&
        apps.isEmpty() && categories.isEmpty() && globalGroups.isEmpty()

internal fun SubsItem.recoveryPlaceholder() = RawSubscription(
    id = id,
    name = UiStrings.backup_subscription_pending,
    version = RECOVERY_VERSION,
    updateUrl = updateUrl,
)

private fun isPristineLocalPlaceholder(text: String, localName: String): Boolean {
    // Strict decoding rejects unknown user fields; RawSubscription equality is identity-based.
    val body = try {
        Json.decodeFromString<RawSubscription>(text)
    } catch (_: SerializationException) {
        return false
    }
    val empty = RawSubscription(id = LOCAL_SUBS_ID, name = localName, version = 0)
    return json.encodeToString(body) == json.encodeToString(empty)
}

/** Keep bodies from legacy or partial backups, using disabled defaults for missing rows. */
internal fun completeSubscriptionMetadata(
    database: SubscriptionConfigSnapshot?,
    subscriptions: List<RawSubscription>,
): SubscriptionConfigSnapshot {
    val snapshot = database ?: SubscriptionConfigSnapshot()
    val existingIds = snapshot.subsItems.mapTo(mutableSetOf()) { it.id }
    val missingRows = subscriptions.filterNot { it.id in existingIds }.mapIndexed { index, subscription ->
        SubsItem(id = subscription.id, order = snapshot.subsItems.size + index)
    }
    return snapshot.copy(subsItems = snapshot.subsItems + missingRows)
}
