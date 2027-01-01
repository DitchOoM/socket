@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, InternalIoApi::class)

package com.ditchoom.quic

import com.ditchoom.io.DescriptorLimits
import com.ditchoom.io.DescriptorRaise
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LateLoopFact
import com.ditchoom.io.LoopWaitedOn
import com.ditchoom.io.StuckLoop
import com.ditchoom.io.StuckLoopFact
import com.ditchoom.io.put
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.put
import com.ditchoom.transport.ConnectPhase
import com.ditchoom.transport.ConnectStep
import com.ditchoom.transport.ConnectSummary
import com.ditchoom.transport.ConnectTiming
import com.ditchoom.transport.EndSummary
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkFacts
import com.ditchoom.transport.LinkTotals
import com.ditchoom.transport.PhaseKind
import com.ditchoom.transport.StepSite
import com.ditchoom.transport.WaitKind
import com.ditchoom.transport.levelOf
import com.ditchoom.transport.levelOfNoLink
import com.ditchoom.transport.put
import com.ditchoom.transport.tls.Tls
import kotlin.time.Duration
import kotlin.time.Instant

// A fact belongs to the layer of the connection it is about. A QUIC connection's connect phases, failure, end, held steps and
// defects are told here, as QuicObserved, shaped as TCP's are (ConnectStep, ConnectSummary, EndSummary), so an app that
// matches those takes every layer, and Tcp shows no QUIC connection.

/** A phase of a QUIC connect began: the same as TCP's [com.ditchoom.transport.PhaseStarted], in this layer. */
@Value
class QuicPhaseStarted internal constructor(
    val phase: PhaseKind,
    val startedAt: Instant,
    override val at: Where,
) : Fact(),
    QuicObserved,
    ConnectStep {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) = out.put("phase", phase)
}

/** A phase of a QUIC connect ended as [phase] says; a lost attempt is a [Level.Warning]. */
@Value
class QuicPhaseEnded internal constructor(
    val phase: ConnectPhase,
    override val at: Where,
) : Fact(),
    QuicObserved,
    ConnectStep {
    override val level: Level
        get() =
            if (phase is ConnectPhase.Attempt && phase.result is com.ditchoom.transport.AttemptResult.Lost) Level.Warning else Level.Info

    override fun write(out: FactWriter) = out.put("phase", phase)
}

/** A QUIC connect answered [failure] after [timing]: a [Level.Warning] when it may work later, else a [Level.Problem]. */
@Value
class QuicConnectFailed internal constructor(
    val failure: Failure,
    override val timing: ConnectTiming,
    override val at: Where,
) : Fact(),
    QuicObserved,
    ConnectSummary {
    override val level: Level get() = levelOfNoLink(failure)

    override fun write(out: FactWriter) {
        out.put("failure", failure)
        out.put("timing", timing)
    }
}

/** A QUIC connection ended with [end] after [lifetime] and [totals] (UDP payload bytes): the end every waiter on it got. */
@Value
class QuicEnded
    @InternalQuicApi
    constructor(
        override val end: End,
        override val totals: LinkTotals,
        override val lifetime: Duration,
        override val at: Where,
    ) : Fact(),
        QuicObserved,
        EndSummary {
        override val level: Level get() = levelOf(end)

        override fun write(out: FactWriter) {
            out.put("end", end)
            out.put("totals", totals)
            out.put("lifetime", lifetime)
        }
    }

/** Something of a QUIC connect has been waited on for [after], and still is: [what] names it. */
@Value
class QuicStillWaiting internal constructor(
    val what: WaitKind,
    val after: Duration,
    override val at: Where,
) : Fact(),
    QuicObserved {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        out.put("what", Shown(what.toString()))
        out.put("after", after)
    }
}

/** A QUIC server accepted the connection [at], from the peer's [remotePort]. */
@Value
class QuicAccepted
    @InternalQuicApi
    constructor(
        val remotePort: Int,
        override val at: Where,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Info

        override fun write(out: FactWriter) = out.put("remotePort", remotePort)
    }

/** One step of [site] held its dispatcher thread for [held], over the [bound] of the config's `SlowStep`: blocking code where a suspend was expected. */
@Value
class QuicStepHeld
    @InternalQuicApi
    constructor(
        val site: StepSite,
        val held: Duration,
        val bound: Duration,
        override val at: Where,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Warning

        override fun write(out: FactWriter) {
            out.put("site", Shown(site.toString()))
            out.put("held", held)
            out.put("bound", bound)
        }
    }

/**
 * A QUIC connection's deadline ran [late] after the time it was armed for, over [bound]: the thread of its loop was held (by a
 * pass, a send or a step) or was not run at all for that long. Every connection on the loop is told the same, at the same
 * moment, so one occurrence over many connections names one stalled loop; a connection that idled out in the meantime says
 * so in its own end.
 */
@Value
class QuicTimerLate
    @InternalQuicApi
    constructor(
        override val late: Duration,
        override val bound: Duration,
        override val at: Where,
    ) : Fact(),
        QuicObserved,
        LateLoopFact {
        override val level: Level get() = Level.Warning
        override val waitedOn: LoopWaitedOn get() = LoopWaitedOn.Deadline

        override fun write(out: FactWriter) {
            out.put("late", late)
            out.put("bound", bound)
        }
    }

/**
 * The loop of this QUIC connection is stuck, as [report] says: it owes something and has not made one step for a bound. Told from outside
 * the loop, once for each stall, to every observed connection on it. Internal until its public shape is decided.
 */
@Value
@InternalQuicApi
class QuicLoopStuck(
    override val report: StuckLoop,
    override val at: Where,
) : Fact(),
    QuicObserved,
    StuckLoopFact {
    override val level: Level get() = Level.Problem

    override fun write(out: FactWriter) = out.put(report)
}

/** The library's own machinery threw [cause] and went on, on a QUIC connection: a bug of ours, never the app's. */
@Value
class QuicDefect
    @InternalQuicApi
    constructor(
        val cause: Throwable,
        override val at: Where,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Problem

        override fun write(out: FactWriter) = out.put("cause", cause)
    }

/** A QUIC server bound with the process's descriptor limit at [limits], below [threshold]: past that many sockets accepts fail with `EMFILE`. */
@Value
class QuicDescriptorLimitLow internal constructor(
    val limits: DescriptorLimits,
    val raise: DescriptorRaise,
    val threshold: Long,
    override val at: Where,
) : Fact(),
    QuicObserved {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        out.put("soft", Shown(limits.soft.toString()))
        out.put("hard", Shown(limits.hard.toString()))
        out.put("raise", Shown(raise.toString()))
        out.put("threshold", threshold)
    }
}

/** The facts a QUIC connect and a QUIC connection's end tell: this layer's own. */
internal object QuicLinkFacts : LinkFacts {
    override fun phaseStarted(
        phase: PhaseKind,
        startedAt: Instant,
        at: Where,
    ): Fact = QuicPhaseStarted(phase, startedAt, at)

    override fun phaseEnded(
        phase: ConnectPhase,
        at: Where,
    ): Fact = QuicPhaseEnded(phase, at)

    /** A QUIC connect's success is [QuicConnected], with the handshake's facts: this is never called. */
    override fun connected(
        timing: ConnectTiming,
        tls: Tls,
        at: Where,
    ): Fact = throw UnsupportedOperationException("a QUIC connect completes as QuicConnected")

    override fun failed(
        failure: Failure,
        timing: ConnectTiming,
        at: Where,
    ): Fact = QuicConnectFailed(failure, timing, at)

    override fun ended(
        end: End,
        totals: LinkTotals,
        lifetime: Duration,
        at: Where,
    ): Fact = QuicEnded(end, totals, lifetime, at)

    override fun stillWaiting(
        what: WaitKind,
        after: Duration,
        at: Where,
    ): Fact = QuicStillWaiting(what, after, at)

    override fun descriptorLimitLow(
        limits: DescriptorLimits,
        raise: DescriptorRaise,
        threshold: Long,
        at: Where,
    ): Fact = QuicDescriptorLimitLow(limits, raise, threshold, at)
}
