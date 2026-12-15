package li.gkd.app.entry

import java.security.SecureRandom

/** Process-local, single-use provenance for intents forwarded by entry activities. */
object EntrySourceTokens {
    const val EXTRA_NONCE = "li.gkd.app.entry.SOURCE_NONCE"
    private val lock = Any()
    private val sources = mutableMapOf<String, String>()
    private val random = SecureRandom()

    fun issue(sourceName: String): String = synchronized(lock) {
        val bytes = ByteArray(32).also(random::nextBytes)
        val nonce = bytes.joinToString("") { byte -> "%02x".format(byte) }
        sources[nonce] = sourceName
        nonce
    }

    fun consume(nonce: String?): String? = synchronized(lock) {
        if (nonce == null) null else sources.remove(nonce)
    }
}
