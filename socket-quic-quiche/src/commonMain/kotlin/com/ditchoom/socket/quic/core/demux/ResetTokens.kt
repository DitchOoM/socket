package com.ditchoom.socket.quic.core.demux

import com.ditchoom.socket.quic.SystemEntropy

/**
 * The secret a server derives its stateless reset tokens from (RFC 9000 §10.3.2). It is drawn from [SystemEntropy] and
 * nothing reads it back: it never leaves the servers that hold it, and no log, trace or flight recording names it.
 */
internal sealed interface ResetKey {
    /** A key the server draws when it is built: it resets the clients of its own connections only, and only until it closes. */
    data object PerServer : ResetKey

    /**
     * One key every server built with it holds, so a server that takes over an address from another resets the clients
     * of the connections the other one held.
     */
    class Shared private constructor(
        internal val words: LongArray,
    ) : ResetKey {
        override fun toString(): String = "ResetKey.Shared"

        companion object {
            fun drawn(random: SystemEntropy = SystemEntropy.shared): Shared = Shared(LongArray(KEY_WORDS) { random.nextLong() })
        }
    }

    companion object {
        /** A key is 256 bits. */
        const val KEY_WORDS = 4
    }
}
