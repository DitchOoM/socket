package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.core.conn.OpLog
import com.ditchoom.quic.quiche.core.observe.MoveWhy
import com.ditchoom.quic.quiche.core.observe.OpKind
import com.ditchoom.quic.quiche.core.observe.StreamSide
import com.ditchoom.quic.quiche.core.sched.SeatReport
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

/** Where one placed stream's handler ran, recorded on its connection's trail as the stages of one handler operation. */
internal class TrailReport(
    private val ops: OpLog,
    private val stream: Long,
) : SeatReport {
    private val mark = ops.mark(OpKind.Handler)

    override fun moved(
        to: StreamSide,
        why: MoveWhy,
    ) = ops.handlerMoved(mark, stream, to, why)

    override fun held(
        on: StreamSide,
        nanos: Long,
    ) = ops.handlerHeld(mark, stream, on, nanos)
}
