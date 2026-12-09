package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.core.sched.HandlerLane

/** What [HandlerSeat.claim] answered. */
internal sealed interface HandlerClaim {
    /** The caller handles the connection's streams on [lane], the pool entered for it, resumed from [after]; then [HandlerSeat.left]. */
    class Claimed(
        val lane: HandlerLane,
        val after: HandlerLane,
    ) : HandlerClaim

    /** Another call handles them already. */
    data object Taken : HandlerClaim

    /** The endpoint stopped: the connection has ended or is ending, and no handler starts. The seat is left as it was. */
    data object Refused : HandlerClaim
}

/** What [HandlerSeat.enter] answered. */
internal sealed interface LaneEntry {
    /** The caller's block runs on [lane], the pool entered for it; it calls [HandlerSeat.left] after. */
    class Entered(
        val lane: HandlerLane,
    ) : LaneEntry

    /** The endpoint stopped: no block is placed. */
    data object Refused : LaneEntry
}
