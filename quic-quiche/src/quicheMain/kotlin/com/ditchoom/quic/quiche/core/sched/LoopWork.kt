package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.transport.loop.InboxItem
import com.ditchoom.transport.loop.LoopPort

/** Work any thread hands a loop. Runs on the loop, once, or is told [gone] once instead. */
internal abstract class LoopWork : InboxItem<LoopWork>() {
    abstract fun run(port: LoopPort<LoopWork, ConnEnd>)

    /** The loop had stopped with [end]; called instead of [run], on the thread that handed the work over or the loop's. */
    abstract fun gone(end: ConnEnd)

    final override fun self(): LoopWork = this
}
