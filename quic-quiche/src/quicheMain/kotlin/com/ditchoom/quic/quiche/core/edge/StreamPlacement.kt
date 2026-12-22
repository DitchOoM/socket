package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.core.conn.OpLog
import com.ditchoom.quic.quiche.core.observe.MoveWhy
import com.ditchoom.quic.quiche.core.observe.OpKind
import com.ditchoom.quic.quiche.core.observe.StreamSide
import com.ditchoom.quic.quiche.core.sched.StreamSeat
import com.ditchoom.quic.quiche.core.sched.Steer
import kotlinx.coroutines.CoroutineDispatcher

/** Where a stream's handler, or a block the library places, runs: a seat of its own, or its connection's one lane. */
internal sealed interface Placement {
    /** Placed apart: on its connection's loop or its endpoint's workers, as its seat steers it. */
    class Seated(
        val seat: StreamSeat,
    ) : Placement

    /** On the lane the connection's acceptor runs on, its home's one lane for the connection. */
    data object OnLane : Placement
}

/**
 * A placed stream's seat, which also records where its handler ran, on its connection's trail as the stages of one handler
 * operation. The seat is its own report: a stream's trail costs no object of its own.
 */
internal class TrailSeat(
    private val ops: OpLog,
    private val stream: Long,
    loop: CoroutineDispatcher,
    workers: CoroutineDispatcher,
    start: StreamSide,
    steer: Steer,
) : StreamSeat(loop, workers, start, steer) {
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
