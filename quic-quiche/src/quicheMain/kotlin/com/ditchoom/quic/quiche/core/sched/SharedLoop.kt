package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.PortWork
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.observe.CallerCounts

/** A loop's port (the shared one, :io-loop) for [LoopWork], counting the wakes other threads make in [callers]. */
internal fun loopPort(
    poller: Poller,
    callers: CallerCounts = CallerCounts(),
): LoopPort<LoopWork, ConnEnd> = LoopPort(poller, callers, LoopWorkKind)

/** [loopPort] for the loop named [name], whose late deadlines are reported under that name. */
internal fun loopPort(
    poller: Poller,
    callers: CallerCounts,
    name: String,
): LoopPort<LoopWork, ConnEnd> = LoopPort(poller, callers, LoopWorkKind, name)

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
