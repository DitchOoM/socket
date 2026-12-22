package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.core.sched.StreamSeat

/** Where a stream's handler, or a block the library places, runs: a seat of its own, or its connection's one lane. */
internal sealed interface Placement {
    /** Placed apart: on its connection's loop or its endpoint's workers, as its seat steers it. */
    class Seated(
        val seat: StreamSeat,
    ) : Placement

    /** On the lane the connection's acceptor runs on, its home's one lane for the connection. */
    data object OnLane : Placement
}
