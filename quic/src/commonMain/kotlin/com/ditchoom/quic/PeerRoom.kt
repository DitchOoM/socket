package com.ditchoom.quic

import kotlin.time.Duration

/** A connection that knows whether its peer may send: what the peer sent and nobody read counts against one window for all streams. */
@InternalQuicApi
interface PeerRoom {
    /** For how long in all, until now, the peer might send no stream data for that. Any thread. */
    fun heldBack(): Duration

    /** Whether it may now. Any thread. */
    fun givesRoom(): Boolean
}
