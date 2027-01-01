package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.io.LookClock
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.LoopTime
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.PortWork
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.observe.CallerCounts

/**
 * A loop's port (the shared one, :io-loop) for [LoopWork], counting the wakes other threads make in [callers]. Its late deadlines are
 * reported under the loop's [name], and who looks at it from outside measures it by [time], the loop's own.
 */
internal fun loopPort(
    poller: Poller,
    time: LoopTime,
    callers: CallerCounts = CallerCounts(),
    name: String = "",
    looks: LookClock = LookClock.Process,
): LoopPort<LoopWork, ConnEnd> = LoopPort(poller, callers, LoopWorkKind, name, time = time, looks = looks)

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
