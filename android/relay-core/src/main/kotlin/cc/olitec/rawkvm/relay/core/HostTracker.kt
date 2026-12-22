package cc.olitec.rawkvm.relay.core

/** What survives a restart. */
data class SavedHost(val address: String, val name: String, val descriptorHash: Long)

data class HostStatus(
    val computer: String?,
    val connected: Boolean,
    val pairing: Boolean,
    val repairNeeded: Boolean,
)

/** The one computer this relay serves. Not thread safe. Times are milliseconds of a monotonic clock. */
class HostTracker(initial: SavedHost?) {
    var saved: SavedHost? = initial
        private set

    private var descriptorHash: Long? = null
    private var pairingEnd: Long = Long.MIN_VALUE
    private var connected: Boolean = false
    private var dirty: Boolean = false
    private var attempts: Int = 0
    private var nextAttempt: Long? = null

    fun takeDirty(): Boolean {
        val was = dirty
        dirty = false
        return was
    }

    fun setDescriptor(hash: Long) {
        descriptorHash = hash
    }

    fun openPairing(durationMs: Long, now: Long) {
        pairingEnd = now + durationMs
    }

    fun closePairing() {
        pairingEnd = Long.MIN_VALUE
    }

    fun onPaired(address: String, name: String, now: Long): Boolean {
        if (now >= pairingEnd) return false
        val hash = descriptorHash ?: return false
        val sameHost = saved?.address == address
        saved = SavedHost(address, name, hash)
        dirty = true
        closePairing()
        // A new computer breaks the old connection; the same one keeps it.
        if (!sameHost) connected = false
        attempts = 0
        nextAttempt = null
        return true
    }

    fun onConnected(address: String): Boolean {
        val current = saved ?: return false
        if (current.address != address) return false
        connected = true
        attempts = 0
        nextAttempt = null
        return true
    }

    fun onDisconnected(address: String, now: Long) {
        val current = saved ?: return
        if (current.address != address) return
        connected = false
        attempts = 0
        nextAttempt = now + FIRST_RETRY_MS
    }

    fun forget() {
        if (saved == null) return
        saved = null
        connected = false
        attempts = 0
        nextAttempt = null
        dirty = true
    }

    fun canSend(): Boolean = connected && !repairNeeded()

    fun status(now: Long): HostStatus =
        HostStatus(
            computer = saved?.let { it.name.ifEmpty { it.address } },
            connected = connected,
            pairing = now < pairingEnd,
            repairNeeded = repairNeeded(),
        )

    fun reconnectDue(now: Long): String? {
        val current = saved ?: return null
        if (descriptorHash == null) return null
        if (connected) return null
        if (now < pairingEnd) return null
        val due = nextAttempt ?: now
        if (now < due) return null
        nextAttempt = now + BACKOFF_SECONDS[minOf(attempts, BACKOFF_SECONDS.lastIndex)] * 1000L
        attempts++
        return current.address
    }

    private fun repairNeeded(): Boolean {
        val current = saved ?: return false
        val hash = descriptorHash ?: return false
        return hash != current.descriptorHash
    }

    private companion object {
        const val FIRST_RETRY_MS = 1_000L
        val BACKOFF_SECONDS = intArrayOf(1, 2, 5, 10, 30, 60)
    }
}
