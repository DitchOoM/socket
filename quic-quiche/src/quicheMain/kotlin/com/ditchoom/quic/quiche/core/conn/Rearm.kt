package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicTimerLate
import com.ditchoom.quic.quiche.core.observe.warning
import com.ditchoom.quic.quiche.core.path.PathEvent
import com.ditchoom.quic.quiche.core.path.PathRead
import com.ditchoom.quic.quiche.core.path.SilenceThreshold
import com.ditchoom.quic.quiche.core.udp.SendBatch
import kotlinx.coroutines.Runnable
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The serve's write into [out]: as quiche paces it, unless the connection is not paced. Datagrams queued to send go
 * only while the connection runs.
 */
internal fun ConnParts.writeOut(
    out: SendBatch,
    paths: Paths,
): Wrote {
    val datagrams = datagramsToWrite()
    val wrote =
        when (val pacing = slots.pacing) {
            is Pacing.Unpaced -> egress.write(out, paths, flight, datagrams)
            is Pacing.ByQuiche -> egress.writePaced(out, paths, pacing.pacer, flight, datagrams)
        }
    datagrams.wroteOut()
    return wrote
}

/** Offers every component's next wake to the connection's timer, then arms it for the earliest. */
internal fun ConnParts.rearm(
    now: Nanos,
    fire: Runnable,
) {
    when (val pacing = slots.pacing) {
        is Pacing.Unpaced -> Unit
        is Pacing.ByQuiche -> pacing.pacer.offerWake(timer.sink, now)
    }
    network.offerWake(timer.sink)
    slots.keepAlive.offerWake(timer.sink)
    slots.ack.offerWake(timer.sink)
    handshake.offerWake(timer.sink)
    life.offerWake(timer.sink)
    slots.resetsAfterAck.offerWake(timer.sink)
    offerPathWake(timer.sink)
    if (slots.ack.deadlineLeft() == Stale.Yes) timer.disarm()
    timer.rearm(now, fire)
}

/**
 * Arms an ended connection that still holds quiche, for its close: quiche's timeout and the linger's wakes. The serve of an
 * ended connection runs none of the other components' steps, so a wake of theirs would stay due, and be offered again at
 * once, for as long as quiche is held.
 */
internal fun ConnParts.rearmEnded(
    now: Nanos,
    fire: Runnable,
) {
    life.offerWake(timer.sink)
    timer.rearm(now, fire)
}

/**
 * The connection's deadline fell due at [now]: quiche's timeout runs, and is recorded, when quiche's own timer has fallen
 * due, and a client's silence watch then reads the expiries it left; while unconfirmed the handshake counts its PTO
 * expiries. A deadline armed from a turn's start falls due before quiche's timer does; a replay that ran its timer
 * there would probe where this endpoint did nothing.
 */
@OptIn(InternalQuicApi::class)
internal fun ConnParts.expired(
    now: Nanos,
    paths: Paths,
) {
    val late = timer.lateBy(now)
    if (late > TIMER_LATE_NANOS) flight.facts.warning { QuicTimerLate(late.nanoseconds, TIMER_LATE, it) }
    // Before quiche's timer runs: its expiry is the first question after the pause.
    if (late >= UNATTENDED_NANOS) on(now, PathEvent.Unattended)
    when (timer.quicheDue()) {
        TimerDue.Due -> {
            slots.ack.mustWrite()
            flight.timerFired(now)
            timer.expire()
            if (flight.facts.info) {
                when (val read = paths.read()) {
                    is PathRead.Read -> flight.facts.lossesSeen(read.lost, read.probes)
                    is PathRead.Unread -> Unit
                }
            }
            on(now, PathEvent.TimerRan)
        }
        TimerDue.NotYet -> Unit
    }
    when (handshake.confirmation()) {
        Confirmation.Pending -> handshake.expired(paths.read())
        Confirmation.Confirmed -> Unit
    }
}

/** A deadline that runs this long after its time was held back by its loop's thread: a pass, a send or a step that did not return, or a thread not run. */
private val TIMER_LATE = 1.seconds
private val TIMER_LATE_NANOS = TIMER_LATE.inWholeNanoseconds

/** A deadline that runs this long after its time leaves a client's path unjudged for the time before ([PathEvent.Unattended]): as long as an answer may take. */
private val UNATTENDED_NANOS = SilenceThreshold.LATE_FLOOR.nanos
