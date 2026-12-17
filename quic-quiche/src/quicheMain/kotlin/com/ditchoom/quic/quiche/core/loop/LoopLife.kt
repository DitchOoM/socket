@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.Published
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.observe.LoopCounts
import com.ditchoom.quic.quiche.core.observe.LoopEnd
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.trace.EndedLoop
import com.ditchoom.trace.Evidence
import com.ditchoom.trace.FlightEvidence
import com.ditchoom.trace.LiveLoop
import com.ditchoom.trace.LoopAnswer
import com.ditchoom.trace.LoopRead
import com.ditchoom.trace.LoopStop
import com.ditchoom.trace.StartedLoop
import kotlinx.coroutines.Runnable
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** How a connection on a loop that stopped for this reason ends. */
internal fun LoopEnd.connEnd(): ConnEnd =
    when (this) {
        is LoopEnd.Closed -> ConnEnd.LoopStopped
        is LoopEnd.Failed -> ConnEnd.LoopFailed(this)
    }

/** This end as the flight evidence records it. */
internal fun LoopEnd.recorded(): LoopStop =
    when (this) {
        is LoopEnd.Closed -> LoopStop.Closed
        is LoopEnd.PassFailed -> LoopStop.PassFailed(failure)
        is LoopEnd.ThreadRefused -> LoopStop.ThreadRefused(failure)
    }

/** Whether a loop runs, as any thread may read it. */
internal sealed interface LoopLife {
    data object Alive : LoopLife

    /** The loop stopped, for [end]. */
    class Stopped(
        val end: LoopEnd,
    ) : LoopLife
}

/** A loop's life, written once by the loop when it stops, and kept with the flight evidence then. */
@Published
internal class LoopLifeCell(
    private val listing: LoopListing,
) {
    private val state = AtomicReference<LoopLife>(LoopLife.Alive)

    fun load(): LoopLife = state.load()

    /** The loop named [loop] stopped, for [end], having counted [counts] and recorded [flight]; on the loop's thread. */
    fun stopped(
        loop: String,
        end: LoopEnd,
        counts: LoopCounts,
        flight: LoopFlight,
    ) {
        state.store(LoopLife.Stopped(end))
        val keeping = FlightEvidence.current() is Evidence.Keeping
        if (!keeping && listing is LoopListing.Unlisted) return
        val tally = counts.tally()
        val events = flight.events()
        listing.stopped(LoopRead.Stopped(tally, events))
        if (keeping) FlightEvidence.add(EndedLoop(loop, end.recorded(), tally, events))
    }
}

/** Whether a loop is listed for a test's failure to read ([StartedLoop]). */
internal sealed interface LoopListing {
    /** The loop stopped, having counted and recorded [read]; on the loop's thread. */
    fun stopped(read: LoopRead.Stopped)

    /** Nothing is kept: the loop started outside a recorded test. */
    data object Unlisted : LoopListing {
        override fun stopped(read: LoopRead.Stopped) = Unit
    }

    /** Listed: asked while it runs, the [Loop] answers itself; once stopped only what it said last is kept, so the list holds no ended loop. */
    @Published
    class Listed(
        loop: Loop,
    ) : LoopListing,
        LiveLoop {
        private val now = AtomicReference<LiveLoop>(LiveLoop { LoopAsk(loop).also(loop.port::submit) })

        override fun stopped(read: LoopRead.Stopped) = now.store(LiveLoop { LoopAnswer { read } })

        override fun ask(): LoopAnswer = now.load().ask()
    }
}

/**
 * [loop] started: while flight evidence is kept it is listed, so a test that fails while the loop still runs reads its
 * counts and recording ([StartedLoop]). One read when nothing is kept.
 */
internal fun listForFailures(loop: Loop): LoopListing =
    when (FlightEvidence.current()) {
        is Evidence.Off -> LoopListing.Unlisted
        is Evidence.Keeping -> LoopListing.Listed(loop).also { FlightEvidence.add(StartedLoop(loop.name, it)) }
    }

/** Work that copies the loop's counts and recording on its own thread, the only one that may read its ring. */
@Published
private class LoopAsk(
    private val loop: Loop,
) : LoopWork(),
    LoopAnswer {
    private val answer = AtomicReference<LoopRead>(LoopRead.Waiting)

    override fun read(): LoopRead = answer.load()

    override fun run(port: LoopPort<LoopWork, ConnEnd>) {
        answer.store(LoopRead.Answered(loop.counts.tally(), loop.flight.events()))
    }

    // The loop has stopped: its port shut after its last write to the ring, so this thread sees every record.
    override fun gone(end: ConnEnd) {
        answer.store(LoopRead.Stopped(loop.counts.tally(), loop.flight.events()))
    }
}

/** Where a loop's own thread stands: running, closing at the end of this pass, or stopped. */
internal sealed interface Run {
    data object Running : Run

    class Closing(
        val then: Runnable,
    ) : Run

    /** The stop began: what it releases is never released again, and the loop never runs another pass. */
    data object Stopped : Run
}
