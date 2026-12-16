package com.ditchoom.quic.quiche.core.observe

import com.ditchoom.io.loop.LoopOnly
import com.ditchoom.io.loop.WakeCause
import com.ditchoom.sansio.PassCounter
import com.ditchoom.trace.LoopTally

/** What one loop did, counted on its thread; read on that thread or after the loop stopped, all but [load]. */
@LoopOnly
internal class LoopCounts(
    /** The loop's pass count as facts carry it: one more at the start of each pass, by the loop's thread. */
    val pass: PassCounter = PassCounter(),
) {
    /** How busy the loop was over its last window of at least [LOAD_WINDOW_NANOS]: any thread reads it. */
    val load = LoopLoad()
    private var windowPassNanos = 0L
    private var windowNanos = 0L
    private var windowStepNanos = 0L
    private var windows = 0L
    private var busyBefore = 0

    var passes = 0L
        private set
    var waits = 0L
        private set
    var datagramsIn = 0L
        private set

    /** Waits that ended with a socket readable: a JDK selector boxes one descriptor above 127 for each. */
    var readableWakes = 0L
        private set
    var datagramsOut = 0L
        private set

    /** The pass in which datagrams were last sent: a reply queued by a callback leaves in the pass that ran it when this is that pass. */
    var lastSendPass = 0L
        private set
    var sendRefusals = 0L
        private set
    var receiveFailures = 0L
        private set

    /** Datagrams larger than a receive slot: dropped before quiche, whose decryption would fail on the cut bytes. */
    var datagramsTruncated = 0L
        private set
    var work = 0L
        private set

    /** Nanoseconds spent in passes, in waits for input, and in the longest single pass. */
    var passNanos = 0L
        private set
    var waitNanos = 0L
        private set
    var longestPassNanos = 0L
        private set

    fun timedPass(nanos: Long) {
        passNanos += nanos
        if (nanos > longestPassNanos) longestPassNanos = nanos
        windowPassNanos += nanos
        windowNanos += nanos
    }

    /** The wait after a pass, which ended at [at] on the loop's clock and may close the load window. */
    fun timedWait(
        nanos: Long,
        at: Long,
    ) {
        waitNanos += nanos
        windowNanos += nanos
        if (windowNanos < LOAD_WINDOW_NANOS) return
        // A window that spans a gap counts every window of it, so a reader that counted them by time reads the same number.
        windows += windowNanos / LOAD_WINDOW_NANOS
        val busy = (windowPassNanos * PER_MILLE / windowNanos).toInt()
        load.publish(LoopWindow.of(windows, busy, (windowStepNanos * PER_MILLE / windowNanos).toInt(), busyBefore), at)
        busyBefore = busy
        windowPassNanos = 0L
        windowNanos = 0L
        windowStepNanos = 0L
    }

    /** A handler step ran on the loop's thread for [nanos], inside a pass. */
    fun stepRan(nanos: Long) {
        windowStepNanos += nanos
    }

    fun passed() {
        passes++
        pass.began()
    }

    fun waited() {
        waits++
    }

    fun woke(cause: WakeCause) {
        if (cause == WakeCause.Readable) readableWakes++
    }

    fun received(count: Int) {
        datagramsIn += count
    }

    fun sent(count: Int) {
        datagramsOut += count
        lastSendPass = passes
    }

    fun refused() {
        sendRefusals++
    }

    fun receiveFailed() {
        receiveFailures++
    }

    fun truncated(count: Int) {
        datagramsTruncated += count
    }

    /** Times the loop cut a socket from lanes that stalled past their bound. */
    var lanesCut = 0L
        private set

    /** Nanoseconds from the loop's making to its thread's first pass; zero for a loop its caller drives. */
    var startedAfterNanos = 0L
        private set

    fun started(afterNanos: Long) {
        startedAfterNanos = afterNanos
    }

    fun cutLanes() {
        lanesCut++
    }

    fun ran(count: Int) {
        work += count
    }

    /** What these counts say, as a failure's evidence keeps it. */
    fun tally(): LoopTally =
        LoopTally(
            passes = passes,
            waits = waits,
            datagramsIn = datagramsIn,
            datagramsOut = datagramsOut,
            sendRefusals = sendRefusals,
            receiveFailures = receiveFailures,
            datagramsTruncated = datagramsTruncated,
            lanesCut = lanesCut,
            startedAfterNanos = startedAfterNanos,
            longestPassNanos = longestPassNanos,
        )

    companion object {
        /** Ten milliseconds of a loop's time: long enough to span many passes, short enough to follow a change. */
        const val LOAD_WINDOW_NANOS = 10_000_000L
        const val PER_MILLE = 1_000L
    }
}
