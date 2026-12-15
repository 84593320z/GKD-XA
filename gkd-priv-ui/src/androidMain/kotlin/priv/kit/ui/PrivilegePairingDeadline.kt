package priv.kit.ui

internal const val MAX_PAIRING_SESSION_MILLIS: Long = 10 * 60 * 1000L

internal fun remainingPairingSessionMillis(
    sessionStartedAtElapsedRealtime: Long,
    nowElapsedRealtime: Long,
    maximumSessionMillis: Long = MAX_PAIRING_SESSION_MILLIS,
): Long =
    (maximumSessionMillis - (nowElapsedRealtime - sessionStartedAtElapsedRealtime).coerceAtLeast(0L))
        .coerceAtLeast(0L)

internal enum class PairingCommandDecision { ALLOW, IGNORE, EXPIRE }

/** Monotonic request IDs let delayed stops distinguish the request they were scheduled for. */
internal class PairingCommandGeneration {
    private var issuedGeneration = 0L
    private var acceptedGeneration = 0L

    @Synchronized
    fun accept(): Long {
        val generation = ++issuedGeneration
        acceptedGeneration = generation
        return generation
    }

    @Synchronized
    fun current(): Long = acceptedGeneration

    @Synchronized
    fun isCurrent(generation: Long): Boolean = generation == acceptedGeneration

    /** A failed enqueue invalidates its ID without rewinding the monotonically issued sequence. */
    @Synchronized
    fun restoreIfCurrent(generation: Long, previous: Long) {
        if (acceptedGeneration == generation) acceptedGeneration = previous
    }

    @Synchronized
    fun mayStop(
        generation: Long,
        requestedOwnerId: String,
        activeOwnerId: String?,
    ): Boolean = generation == acceptedGeneration && requestedOwnerId == activeOwnerId

    @Synchronized
    fun startIdForStop(
        generation: Long,
        requestedOwnerId: String,
        activeOwnerId: String?,
        latestDeliveredStartId: Int,
    ): Int? = latestDeliveredStartId.takeIf {
        generation == acceptedGeneration && requestedOwnerId == activeOwnerId && it > 0
    }
}

/** A replaced notification must never act on the session that replaced it, even for the same owner. */
internal data class PairingNotificationSession(
    val ownerId: String,
    val actionUri: String,
    val startedAtElapsedRealtime: Long,
) {
    fun check(
        nowElapsedRealtime: Long,
        stopping: Boolean,
        commandOwnerId: String? = ownerId,
        commandUri: String? = actionUri,
        requiresInput: Boolean = false,
        acceptsInput: Boolean = true,
    ): PairingCommandDecision = when {
        commandOwnerId != ownerId || commandUri != actionUri || stopping -> PairingCommandDecision.IGNORE
        remainingPairingSessionMillis(startedAtElapsedRealtime, nowElapsedRealtime) == 0L ->
            PairingCommandDecision.EXPIRE
        requiresInput && !acceptsInput -> PairingCommandDecision.IGNORE
        else -> PairingCommandDecision.ALLOW
    }
}
