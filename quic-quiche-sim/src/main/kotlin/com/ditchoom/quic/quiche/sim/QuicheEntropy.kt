package com.ditchoom.quic.quiche.sim

/** Pins the calling thread's seeded random stream in the simulation library, and releases it. */
interface QuicheRandomPin {
    /** Every draw quiche makes on this thread follows [state] until [clearThreadRandomState]. */
    fun setThreadRandomState(state: Long)

    /** quiche's draws on this thread are BoringSSL's again. */
    fun clearThreadRandomState()
}

/** Whether quiche skips a packet number (RFC 9000 §21.4) before the next packet it writes. */
enum class QuicheSkip {
    /** As quiche draws it. */
    Drawn,

    /** It skips none. */
    Kept,

    /** It skips one, and none after it. */
    Skipped,
}

/** Tells quiche on the calling thread where to skip a packet number, in the simulation library. */
fun interface QuicheSkipPin {
    fun tellSkip(next: QuicheSkip)
}

/**
 * Which source quiche draws its own random bytes from for a connection: packet-number skips, PATH_CHALLENGE data.
 * TLS draws are BoringSSL's in both.
 */
sealed interface QuicheEntropy {
    /** BoringSSL's `RAND_bytes`; nothing is pinned. */
    object Os : QuicheEntropy

    /** quiche's draws follow [seed], pinned through [pin]. */
    class Seeded(
        val seed: Long,
        val pin: QuicheRandomPin,
    ) : QuicheEntropy
}

/** Decides a connection's [QuicheEntropy]; read once, when the connection's quiche binding is built. */
fun interface QuicheEntropySource {
    fun quicheEntropy(): QuicheEntropy
}
