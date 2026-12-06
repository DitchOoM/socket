package com.ditchoom.socket.quic.core.sched

import com.ditchoom.socket.loop.LoopPort
import com.ditchoom.socket.loop.Poller
import com.ditchoom.socket.loop.PortWork
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.observe.CallerCounts

/** A loop's port (the shared one, :socket-loop) for [LoopWork], counting the wakes other threads make in [callers]. */
internal fun loopPort(
    poller: Poller,
    callers: CallerCounts = CallerCounts(),
): LoopPort<LoopWork, ConnEnd> = LoopPort(poller, callers, LoopWorkKind)

/** How the shared port runs the core's [LoopWork]: [LoopWork.run], or [LoopWork.gone] once the loop has stopped. */
private object LoopWorkKind : PortWork<LoopWork, ConnEnd> {
    override fun run(
        work: LoopWork,
        port: LoopPort<LoopWork, ConnEnd>,
    ) = work.run(port)

    override fun gone(
        work: LoopWork,
        end: ConnEnd,
    ) = work.gone(end)
}
