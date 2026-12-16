package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.quic.DropReason
import com.ditchoom.transport.trace.TraceEvent

/** Why a connection dropped a datagram, as its flight recording names it: a trace line `DROP <type> <detail>`. */
internal enum class DropWhy {
    /** Quiche wrote it for a path no socket of ours holds: a client's own address that is gone, or a server's unknown peer. */
    NoSocketForPath,

    /** It came from a peer address beyond the most a server connection follows. */
    TooManyPeerAddresses,
    ;

    /** The reason as a fact names it. */
    val reason: DropReason
        get() =
            when (this) {
                NoSocketForPath -> DropReason.NoSocketForPath
                TooManyPeerAddresses -> DropReason.TooManyPeerAddresses
            }

    /** The trace's [TraceEvent.Drop.type]: this reason's qualified name. */
    val type: String get() = DROP_TYPE_PREFIX + name
}

private const val DROP_TYPE_PREFIX = "com.ditchoom.quic.quiche.core.conn.DropWhy."
