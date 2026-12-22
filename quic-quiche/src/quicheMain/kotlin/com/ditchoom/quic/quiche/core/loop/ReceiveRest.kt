package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.loop.LoopOnly
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.sched.LoopWork
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What the last pass's reads of the carrying socket came to. */
internal enum class CarryingRead {
    /** Nothing waited, or the socket was not read. */
    Nothing,

    /** Datagrams, and no error after them. */
    Took,

    /** An error with no name, on a socket that reports itself open; datagrams may have come before it. */
    FailedAfterSome,
    Failed,
    ;

    fun failed(): Boolean = this == FailedAfterSome || this == Failed
}

/** Whether a socket is read, and watched by the poller. */
internal enum class Reading {
    On,

    /** Off the poller, and not read, until the pause is over. */
    Resting,

    /** The pause is over: this pass puts the socket back. */
    Due,
}

/** What follows a read that fails with an error that has no name. */
internal sealed interface FailedReads {
    /** One peer's socket: [com.ditchoom.quic.quiche.core.udp.SocketErrors] counts them, and enough in a row end it. */
    data object EndTheSocket : FailedReads

    /** A socket of many peers rests and is read again. */
    class Rest(
        val rest: ReceiveRest,
    ) : FailedReads
}

/**
 * How long a socket of many peers is left alone when reading it fails with an error that has no name: [SHORTEST], doubled at each failure
 * in a row up to [LONGEST], and back to [SHORTEST] once a datagram came. The error may be the next read's too, and the poller would report
 * it at once each time; the socket itself is never given up for it. The pause is on the loop's own clock. Sends go on meanwhile, and one
 * that waits for room is offered again each [SHORTEST] ([lookAgain]), as the poller, which would tell of the room, does not watch. The loop
 * thread only.
 */
@LoopOnly
internal class ReceiveRest(
    private val port: LoopPort<LoopWork, ConnEnd>,
    /** Told once for each length the pause grows to: the length, and the failures in a row that led to it. */
    private val told: (pause: Duration, failures: Int) -> Unit,
) {
    var reading = Reading.On
        private set
    private var next = SHORTEST
    private var failures = 0
    private val over = port.rearmable { if (reading == Reading.Resting) reading = Reading.Due }

    /** Nothing but a pass: every pass offers the socket what waits for room. The pause keeps its own end, [over]. */
    private val look = port.rearmable { }

    /** A datagram came: the next failure starts from the shortest pause again. */
    fun took() {
        next = SHORTEST
        failures = 0
    }

    /** The read at [now] failed: the socket rests. */
    fun failed(now: Nanos) {
        failures++
        val pause = next
        next = minOf(pause * 2, LONGEST)
        reading = Reading.Resting
        port.arm(over, Nanos(now.value + pause.inWholeNanoseconds))
        if (pause < LONGEST || failures == GROWTHS) told(pause, failures)
    }

    /** The pass at [now] ends with a send that waits for room: while the socket rests, the next pass comes within [SHORTEST]. */
    fun lookAgain(now: Nanos) {
        if (reading == Reading.Resting) port.arm(look, Nanos(now.value + SHORTEST.inWholeNanoseconds))
    }

    /** The socket is watched and read again. */
    fun resumed() {
        reading = Reading.On
        look.disarm()
    }

    /** The socket left the loop. */
    fun left() {
        reading = Reading.On
        over.disarm()
        look.disarm()
    }

    companion object {
        val SHORTEST: Duration = 10.milliseconds
        val LONGEST: Duration = 1.seconds

        /** The failure in a row whose pause is the first of [LONGEST]: 10, 20, 40, 80, 160, 320, 640 ms, then a second. */
        private const val GROWTHS = 8
    }
}
