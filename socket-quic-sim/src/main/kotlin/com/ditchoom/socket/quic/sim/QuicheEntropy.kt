package com.ditchoom.socket.quic.sim

/** Pins the calling thread's seeded random stream in the simulation library, and releases it. */
interface QuicheRandomPin {
    /** Every draw quiche makes on this thread follows [state] until [clearThreadRandomState]. */
    fun setThreadRandomState(state: Long)

    /** quiche's draws on this thread are BoringSSL's again. */
    fun clearThreadRandomState()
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
