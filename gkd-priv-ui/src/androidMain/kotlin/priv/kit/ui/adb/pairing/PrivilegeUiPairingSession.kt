// GKD-XA modification: guard the first submission and the session deadline. See gkd-priv-ui/README.md.
package priv.kit.ui.adb.pairing

import kotlinx.coroutines.Job
import priv.kit.ui.PrivilegeUiAdbPairingStatus
import priv.kit.ui.remainingPairingSessionMillis

/** Owns the resources and identity of one pairing flow, independently of its presentation. */
internal class PrivilegeUiPairingSession(
    private val acquirePermit: () -> AutoCloseable?,
    private val elapsedRealtime: () -> Long,
) : AutoCloseable {
    private val permitLock = Any()
    private var permit: AutoCloseable? = null
    private var generation = 0
    private var job: Job? = null
    var startedAtElapsedRealtime: Long? = null
        private set
    var submitting: Boolean = false
        private set
    val expired: Boolean
        get() = startedAtElapsedRealtime?.let { remainingPairingSessionMillis(it, elapsedRealtime()) == 0L } == true
    var port: Int? = null
        private set
    var deviceName: String? = null
        private set

    fun acquire(): Boolean = synchronized(permitLock) {
        if (permit != null) return@synchronized true
        permit = acquirePermit() ?: return@synchronized false
        true
    }

    fun begin(deviceName: String?): Int {
        val startedAt = startedAtElapsedRealtime ?: elapsedRealtime()
        invalidate()
        startedAtElapsedRealtime = startedAt
        this.deviceName = deviceName
        return generation
    }

    fun acceptsInput(status: PrivilegeUiAdbPairingStatus): Boolean =
        startedAtElapsedRealtime != null && !submitting && !expired &&
            status != PrivilegeUiAdbPairingStatus.PAIRING && status.isPrivilegeUiPairingSessionActive()

    /** Serialized on Main: a second submit must not call cancel on the first submit's job. */
    fun trySubmit(): Int? {
        if (submitting || startedAtElapsedRealtime == null || expired) return null
        submitting = true
        return nextOperation()
    }

    fun submissionFailed(id: Int) {
        if (isCurrent(id)) submitting = false
    }

    private fun nextOperation(): Int {
        val next = ++generation
        val previous = job
        job = null
        previous?.cancel()
        return next
    }

    fun isCurrent(id: Int): Boolean = generation == id

    fun discovered(port: Int, deviceName: String?) {
        this.port = port
        this.deviceName = deviceName
    }

    fun lostEndpoint() {
        port = null
    }

    fun attach(id: Int, nextJob: Job) {
        if (!isCurrent(id)) {
            nextJob.cancel()
            return
        }
        job = nextJob
        nextJob.start()
    }

    fun finishOperation() {
        // The completing coroutine must remain active for post-pairing TCP setup.
        job = null
        invalidate()
    }

    fun invalidate() {
        nextOperation()
        startedAtElapsedRealtime = null
        submitting = false
        port = null
        deviceName = null
    }

    fun release() {
        val released = synchronized(permitLock) { permit.also { permit = null } }
        released?.close()
    }

    override fun close() {
        invalidate()
        release()
    }
}
