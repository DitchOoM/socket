package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.sched.QueuedOnce

/**
 * Work handed to its connection again and again, queued at most once: a hand while it is queued is left to the run still to come. Both
 * ways out of the queue, run and refused by the connection's end, let it be handed again before they do anything: a hand that comes
 * during either is not lost.
 */
internal abstract class HandedOnceWork : ConnWork() {
    private val queued = QueuedOnce<ConnWork>(this)

    /** Any thread: calls [queue] with this work, unless it is queued. */
    inline fun hand(queue: (ConnWork) -> Unit) {
        if (claims()) queue(this)
    }

    /** Whether this hand queues the work. */
    fun claims(): Boolean = queued.claims()

    /** Its run begins, whoever runs it: a hand from here on queues it again. */
    fun begins() = queued.running()

    final override fun run(inside: Inside) {
        begins()
        runs(inside)
    }

    final override fun gone(end: ConnEnd) {
        begins()
        refused(end)
    }

    /** As [ConnWork.run]. */
    protected abstract fun runs(inside: Inside)

    /** As [ConnWork.gone]: it may come again, for a hand made after the end. */
    protected abstract fun refused(end: ConnEnd)
}
