@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.io.InternalIoApi
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Reading a socket went on failing with [why], which does not say that the socket is gone, until the pause between two reads was the longest ([ReadPause]). */
@InternalIoApi
class FailingRead(
    val why: DatagramRefusal.NotNow,
    val failures: Int,
) {
    override fun toString(): String =
        "reading a datagram socket has failed $failures times in a row, the last time with $why; it is tried on"
}

/** Told that a socket's reads go on failing, on the thread that reads. Must not throw and must not block. */
@InternalIoApi
fun interface FailingReadSink {
    fun failing(report: FailingRead)

    @InternalIoApi
    companion object {
        /** Tells nothing. */
        val None: FailingReadSink = FailingReadSink { }
    }
}

/**
 * Where a channel reports reads that go on failing, as a loop reports itself to [com.ditchoom.io.LateLoops]: once each time the pause has
 * grown to its longest. The receiver itself is told nothing, since nothing arrived and the socket is not closed. With no listener a report
 * is one atomic read.
 */
@InternalIoApi
object FailingReads {
    private val listener = AtomicReference(FailingReadSink.None)

    /** Any thread: [report] reaches the listener, when there is one. */
    fun report(report: FailingRead) = listener.load().failing(report)

    /** Any thread: [sink] is told every report from now on, in place of the one before; [FailingReadSink.None] stops it. Answers the one it replaces. */
    fun listen(sink: FailingReadSink): FailingReadSink = listener.exchange(sink)
}
