package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.transport.loop.LoopPort

/** Loop work that hands a lane whose datagrams the network refused to the [SendPort] that finishes them. One per lane, built once. */
internal class AdoptLane(
    private val socket: SendPort,
    private val lane: CallerSend,
) : LoopWork() {
    override fun run(port: LoopPort<LoopWork, ConnEnd>) = socket.adopt(lane)

    // The loop has stopped: the datagrams have nowhere to go.
    override fun gone(end: ConnEnd) = Unit
}
