@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.AroundVpn
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.buffer.ByteCount
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LateLoopFact
import com.ditchoom.io.LoopWaitedOn
import com.ditchoom.io.StuckLoop
import com.ditchoom.io.StuckLoopFact
import com.ditchoom.io.put
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.RefusedDial
import com.ditchoom.outcome.Value
import com.ditchoom.outcome.passes
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.CloseWaits
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.put
import com.ditchoom.transport.tls.Tls
import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * What a connection or a server tells the observer of its config ([TransportConfig.observe] with `Tcp`). Connect timing comes
 * at two grains in one tree: [ConnectStep] as each phase starts and ends, and one [ConnectSummary] per connect with
 * every phase in it; `is ConnectStep` or `is ConnectSummary` takes only the grain wanted.
 *
 * ```kotlin skip="the tracer and the meter are the app's own"
 * Observer { e ->
 *     when (e) {
 *         is Connected -> e.timing.phases.forEach { p -> tracer.span(p, p.startedAt, p.took) }
 *         is ConnectFailed -> tracer.failed(e.failure, e.timing.total)
 *         is Ended -> meter.record(e.at, e.totals.bytesIn, e.totals.bytesOut, e.lifetime)
 *         else -> {}
 *     }
 * }
 * ```
 */
sealed interface SocketObserved : Observed

/**
 * The slot in [SocketObserved] for the facts a layer above this module owns (`:tcp`'s `TcpFact`): a layer's own sealed type
 * extends it, so the layer's `when` is exhaustive over that sealed type, and this module's `when` names the slot once.
 */
interface SocketLayerFact : SocketObserved

/** One phase of a TCP or QUIC connect as it happens: [PhaseStarted], then its [PhaseEnded]. */
interface ConnectStep : Observed

/**
 * A connect's one summary, with every phase that ran: [Connected] or [ConnectFailed]; a QUIC connect's success is
 * quic's `QuicConnected`, with its handshake's facts.
 */
interface ConnectSummary : Observed {
    val timing: ConnectTiming
}

/**
 * A link's end, as every layer tells it: [end] (the one every waiter on it got), after [lifetime] and [totals]. TCP's is [Ended]
 * and QUIC's is `QuicEnded`, each in its own layer; `is EndSummary` takes both.
 */
interface EndSummary : Observed {
    val end: End
    val totals: LinkTotals
    val lifetime: Duration
}

/** A connect phase of kind [phase] began at [startedAt]. */
@Value
class PhaseStarted internal constructor(
    val phase: PhaseKind,
    val startedAt: Instant,
    override val at: Where,
) : Fact(),
    SocketObserved,
    ConnectStep {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) = out.put("phase", phase)
}

/** A connect phase ended as [phase] says. A lost attempt is a [Level.Warning]. */
@Value
class PhaseEnded internal constructor(
    val phase: ConnectPhase,
    override val at: Where,
) : Fact(),
    SocketObserved,
    ConnectStep {
    override val level: Level
        get() = if (phase is ConnectPhase.Attempt && phase.result is AttemptResult.Lost) Level.Warning else Level.Info

    override fun write(out: FactWriter) = out.put("phase", phase)
}

/**
 * [host] was looked up as the system does it, on a network the system chose, though the connect may use only [networks]: no platform's lookup is
 * put on a network yet. Whoever runs that network's resolver sees the name. A dial of an address looks nothing up.
 */
@Value
class LookedUpOffChoice internal constructor(
    val host: String,
    val networks: AllowedNetworks,
    override val at: Where,
) : Fact(),
    SocketObserved {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        out.put("host", Shown(host))
        out.put("networks", Shown(networks.toString()))
    }
}

/**
 * A VPN came up beside the network this connection runs on, which it may not go around ([AroundVpn.Never]): the connection goes on where it
 * is. Told once for each VPN, as every layer tells it: TCP's is [BesideVpn], QUIC's `QuicBesideVpn`, each in its own layer.
 */
interface RunsBesideVpn : Observed {
    /** The network the connection is on. */
    val network: ConnectionNetwork

    /** Whether it is known to be a VPN. */
    val vpn: VpnSeen
}

/**
 * [RunsBesideVpn] of a TCP connection: it cannot move, and finishes on [network]. An HTTP client gives it no new call and closes it once those it
 * carries are over. An app that wants all it sends in the VPN ends the connection and dials again.
 */
@Value
class BesideVpn
    @InternalSocketApi
    constructor(
        override val network: ConnectionNetwork,
        override val vpn: VpnSeen,
        override val at: Where,
    ) : Fact(),
        SocketObserved,
        RunsBesideVpn {
        override val level: Level get() = Level.Warning

        override fun write(out: FactWriter) {
            out.put("network", Shown(network.toString()))
            out.put("vpn", Shown(vpn.name))
        }
    }

/** The connect completed after [timing], carrying [tls]. */
@Value
class Connected
    @InternalSocketApi
    constructor(
        override val timing: ConnectTiming,
        val tls: Tls,
        override val at: Where,
    ) : Fact(),
        SocketObserved,
        ConnectSummary {
        override val level: Level get() = Level.Info

        override fun write(out: FactWriter) {
            out.put("timing", timing)
            out.put("tls", tls)
        }
    }

/** The level of a dial that made no link for [failure]: a [Level.Warning] when a later one may, [Level.Info] when we ended it ourselves, else a [Level.Problem]. */
@OptIn(InternalOutcomeApi::class)
@InternalSocketApi
fun levelOfNoLink(failure: Failure): Level =
    when {
        failure is End.ByUs -> Level.Info
        failure is RefusedDial || failure.kind.passes -> Level.Warning
        else -> Level.Problem
    }

/** The connect answered [failure] after [timing]: see [levelOfNoLink]. */
@Value
class ConnectFailed
    @InternalSocketApi
    constructor(
        val failure: Failure,
        override val timing: ConnectTiming,
        override val at: Where,
    ) : Fact(),
        SocketObserved,
        ConnectSummary {
        override val level: Level
            get() = levelOfNoLink(failure)

        override fun write(out: FactWriter) {
            out.put("failure", failure)
            out.put("timing", timing)
        }
    }

/** A server accepted the connection [at], from the peer's [remotePort]. */
@Value
class Accepted
    @InternalSocketApi
    constructor(
        val remotePort: Int,
        override val at: Where,
    ) : Fact(),
        SocketObserved {
        override val level: Level get() = Level.Info

        override fun write(out: FactWriter) = out.put("remotePort", remotePort)
    }

/**
 * A server closed the connection from the peer's [remotePort] before any handler saw it, because preparing it failed as
 * [failure] says: its socket options, its registration with the loop, a shortage of descriptors or memory, or a peer that was
 * already gone. Only that one connection ends, its descriptor closed; the listener and every other connection go on, and the
 * handler is never called for it.
 */
@Value
class AcceptFailed
    @InternalSocketApi
    constructor(
        val remotePort: Int,
        val failure: Failure,
        override val at: Where,
    ) : Fact(),
        SocketObserved {
        override val level: Level get() = Level.Warning

        override fun write(out: FactWriter) {
            out.put("remotePort", remotePort)
            out.put("failure", failure)
        }
    }

/**
 * A TLS server closed the connection from the peer's [remotePort] because its handshake failed, as [failure] says
 * ([TlsFault.HandshakeFailed], [TransportFailure.Tls.NoApplicationProtocol], [TransportFailure.Tls.ClientCertificateRejected], …). The listener
 * goes on accepting.
 */
@Value
class HandshakeRefused
    @InternalSocketApi
    constructor(
        val remotePort: Int,
        val failure: TransportException,
        override val at: Where,
    ) : Fact(),
        SocketObserved {
        override val level: Level get() = Level.Warning

        override fun write(out: FactWriter) {
            out.put("remotePort", remotePort)
            out.put("failure", failure)
        }
    }

/**
 * A TLS server closed [count] connections whose handshakes were not over, because it had as many handshakes in flight as it runs at once: the
 * ones that had said nothing for longest, or a new one where none could make room. In a flood many are told together, and what is
 * told adds up to every one of them; none is told as [HandshakeRefused]. The listener goes on accepting.
 */
@Value
class HandshakesTurnedAway
    @InternalSocketApi
    constructor(
        val count: Int,
        override val at: Where,
    ) : Fact(),
        SocketObserved {
        override val level: Level get() = Level.Warning

        override fun write(out: FactWriter) = out.put("count", count)
    }

/**
 * The connection ended with [end], the one every waiter on it got, after [lifetime] and [totals]. Its level is the
 * end's: a finish or a close is [Level.Info], a lost link or a reset [Level.Warning], a throw or a broken protocol
 * [Level.Problem]. A server handler that threw ends its connection with [End.Threw].
 */
@Value
class Ended
    @InternalSocketApi
    constructor(
        override val end: End,
        override val totals: LinkTotals,
        override val lifetime: Duration,
        override val at: Where,
    ) : Fact(),
        SocketObserved,
        EndSummary {
        override val level: Level get() = levelOf(end)

        override fun write(out: FactWriter) {
            out.put("end", end)
            out.put("totals", totals)
            out.put("lifetime", lifetime)
        }
    }

/**
 * Our end of a TLS connection said goodbye, or did not: [outcome], after [bytesOut] application bytes were handed to the
 * link. Told once, before the [Ended] it belongs to. Only a TLS connection tells it.
 */
@Value
class Goodbye internal constructor(
    val outcome: GoodbyeOutcome,
    val bytesOut: ByteCount,
    override val at: Where,
) : Fact(),
    SocketObserved {
    override val level: Level
        get() =
            when (outcome) {
                GoodbyeOutcome.Sent, GoodbyeOutcome.AlreadySent, GoodbyeOutcome.Aborted -> Level.Info
                GoodbyeOutcome.Cut, GoodbyeOutcome.PeerGone, GoodbyeOutcome.LimitReached -> Level.Warning
            }

    override fun write(out: FactWriter) {
        out.put("outcome", Shown(outcome.toString()))
        out.put("bytesOut", bytesOut)
    }
}

/** What became of the TLS close_notify when our end of a connection closed. Only `Sent` and [AlreadySent] end as a normal end for the peer. */
sealed interface GoodbyeOutcome {
    /** close_notify went out after every byte already written, and the connection's FIN follows it. */
    data object Sent : GoodbyeOutcome

    /** Our direction had ended before the close (a half close): the peer already has the close_notify. */
    data object AlreadySent : GoodbyeOutcome

    /** None sent: a record of ours or the peer's failed, or a write was cut half way, so this end is not a normal one. */
    data object Cut : GoodbyeOutcome

    /** None sent: the connection was aborted (a reset), which must not look like a normal end. */
    data object Aborted : GoodbyeOutcome

    /** None sent: writing it failed, the peer being gone. */
    data object PeerGone : GoodbyeOutcome

    /** None (or only part of it) sent: the close's limit passed first. */
    data object LimitReached : GoodbyeOutcome
}

/**
 * [by] asked the connection [at] to close, and it waits for [waits] before it is over ([CloseWaits.Immediate] for an abort, which
 * waits for nothing). Told once, when the close is asked, before the end: a shutdown that hangs shows what it hangs on.
 */
@Value
class SocketCloseAsked internal constructor(
    override val at: Where.Link,
    val by: CloseAsker,
    val waits: CloseWaits,
) : Fact(),
    SocketObserved {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) {
        out.put("by", Shown(by.name))
        out.put("waits", Shown(waits.name))
    }
}

/** Something has been waited on for [after] and still is: [what] names it. Nothing is interrupted. */
@Value
class StillWaiting internal constructor(
    val what: WaitKind,
    val after: Duration,
    override val at: Where,
) : Fact(),
    SocketObserved {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        out.put("what", Shown(what.toString()))
        out.put("after", after)
    }
}

/**
 * One step of [site] held its dispatcher thread for [held], over the [bound] of the config's [SlowStep]: blocking code
 * where a suspend was expected. Reported once a step.
 */
@Value
class StepHeld internal constructor(
    val site: StepSite,
    val held: Duration,
    val bound: Duration,
    override val at: Where,
) : Fact(),
    SocketObserved {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        out.put("site", Shown(site.toString()))
        out.put("held", held)
        out.put("bound", bound)
    }
}

/**
 * The loop that serves this connection ran a deadline [late] after its time, over [bound] (measured on the loop's own clock):
 * its thread was held by a pass, a callback or a step, or was not run, for that long. Every connection seated on the loop is
 * told the same, once for each stall, so one stall reads as one. Told only when it happens, never per pass.
 */
@OptIn(InternalIoApi::class)
@Value
class LoopLate internal constructor(
    override val late: Duration,
    override val bound: Duration,
    override val at: Where,
) : Fact(),
    SocketObserved,
    LateLoopFact {
    override val level: Level get() = Level.Warning
    override val waitedOn: LoopWaitedOn get() = LoopWaitedOn.Deadline

    override fun write(out: FactWriter) {
        out.put("late", late)
        out.put("bound", bound)
    }
}

/**
 * The loop that serves this connection is stuck, as [report] says: it owes something and has not made one step for a bound. Told from
 * outside the loop, once for each stall, to every observed connection on it. Internal until its public shape is decided.
 */
@OptIn(InternalIoApi::class)
internal class LoopStuck(
    override val report: StuckLoop,
    override val at: Where,
) : Fact(),
    SocketLayerFact,
    StuckLoopFact {
    override val level: Level get() = Level.Problem

    override fun write(out: FactWriter) = out.put(report)
}

/** The library's own machinery threw [cause] and went on: a bug of ours, never the app's. */
@Value
class Defect internal constructor(
    val cause: Throwable,
    override val at: Where,
) : Fact(),
    SocketObserved {
    override val level: Level get() = Level.Problem

    override fun write(out: FactWriter) = out.put("cause", cause)
}

/** What one connect took: from [startedAt], [total] in all, and each phase that ran, in the order they started. */
class ConnectTiming
    @InternalSocketApi
    constructor(
        val startedAt: Instant,
        val total: Duration,
        val phases: List<ConnectPhase>,
    ) {
        override fun equals(other: Any?): Boolean =
            other is ConnectTiming && other.startedAt == startedAt && other.total == total && other.phases == phases

        override fun hashCode(): Int = (31 * startedAt.hashCode() + total.hashCode()) * 31 + phases.hashCode()

        override fun toString(): String = "$total: ${phases.joinToString()}"
    }

/**
 * A phase of a connect that ran: it began at [startedAt] and took [took]. One that did not run is absent from
 * [ConnectTiming.phases] (an IP literal has no [Resolve], plaintext no [Tls]), never there as zero.
 */
sealed interface ConnectPhase {
    val startedAt: Instant
    val took: Duration

    /** The name resolved to [addresses]. */
    @Value
    class Resolve
        @InternalSocketApi
        constructor(
            val host: String,
            val addresses: List<IpAddress>,
            override val startedAt: Instant,
            override val took: Duration,
        ) : ConnectPhase {
            override fun toString(): String = "Resolve($took, ${addresses.size} addresses)"
        }

    /** One attempt at [address]:[port], which came to [result]. A QUIC attempt is its handshake. */
    @Value
    class Attempt
        @InternalSocketApi
        constructor(
            val address: IpAddress,
            val port: Int,
            val result: AttemptResult,
            override val startedAt: Instant,
            override val took: Duration,
        ) : ConnectPhase {
            override fun toString(): String =
                "Attempt(${if (address.family == IpFamily.V6) "[$address]" else address}:$port, $took, $result)"
        }

    /** The TLS handshake over the connected socket settled [negotiated]. */
    @Value
    class Tls internal constructor(
        val negotiated: com.ditchoom.transport.tls.Tls.Negotiated,
        override val startedAt: Instant,
        override val took: Duration,
    ) : ConnectPhase {
        override fun toString(): String = "Tls($took, ${negotiated.version}, ${negotiated.alpn})"
    }

    /** The winning QUIC attempt's handshake; what it settled is the `QuicConnected` summary's. */
    @Value
    class Handshake internal constructor(
        override val startedAt: Instant,
        override val took: Duration,
    ) : ConnectPhase {
        override fun toString(): String = "Handshake($took)"
    }
}

/** Which phase a [PhaseStarted] began. */
sealed interface PhaseKind {
    /** Resolving [host]. */
    @Value
    class Resolve
        @InternalSocketApi
        constructor(
            val host: String,
        ) : PhaseKind

    /** An attempt at [address]:[port]. */
    @Value
    class Attempt
        @InternalSocketApi
        constructor(
            val address: IpAddress,
            val port: Int,
        ) : PhaseKind

    /** The TLS handshake. */
    data object Tls : PhaseKind
}

/** What one connect attempt came to. */
sealed interface AttemptResult {
    /** It connected first: the connection answered. */
    data object Won : AttemptResult

    /** It failed with [failure]. */
    @Value
    class Lost internal constructor(
        val failure: Failure,
    ) : AttemptResult

    /** Another attempt won (or the connect was given up) first: this one was cancelled, or closed if it connected late. */
    data object Cancelled : AttemptResult
}

/**
 * The bytes a connection carried over its life: [bytesIn] read from the peer, [bytesOut] handed to it, and [peakUnsent], the
 * most it ever held in the kernel's send queue that was never sent (0 where the connection has no unsent limit: see
 * `UnsentLimitUnavailable`; and 0 for a connection that never had to wait on it).
 */
class LinkTotals
    @InternalSocketApi
    constructor(
        val bytesIn: ByteCount,
        val bytesOut: ByteCount,
        val peakUnsent: ByteCount = ByteCount.ZERO,
    ) {
        override fun equals(other: Any?): Boolean =
            other is LinkTotals && other.bytesIn == bytesIn && other.bytesOut == bytesOut && other.peakUnsent == peakUnsent

        override fun hashCode(): Int = (31 * bytesIn.hashCode() + bytesOut.hashCode()) * 31 + peakUnsent.hashCode()

        override fun toString(): String =
            "in=${bytesIn.inWholeBytes} B out=${bytesOut.inWholeBytes} B" +
                if (peakUnsent.inWholeBytes > 0) " peakUnsent=${peakUnsent.inWholeBytes} B" else ""
    }

/** What a [StillWaiting] waits on. An open set: later releases may add kinds. */
@JvmInline
value class WaitKind private constructor(
    private val code: Int,
) {
    override fun toString(): String =
        when (code) {
            0 -> "SendRoom"
            1 -> "Close"
            2 -> "CertificateCheck"
            else -> "LosingAttemptClose"
        }

    companion object {
        /** A send, for room: the peer is not reading. */
        val SendRoom: WaitKind = WaitKind(0)

        /** A close to finish. */
        val Close: WaitKind = WaitKind(1)

        /** The platform's check of the server's certificate. */
        val CertificateCheck: WaitKind = WaitKind(2)

        /** The close of a connect attempt that connected after another won. */
        val LosingAttemptClose: WaitKind = WaitKind(3)
    }
}

/** Whose code a [StepHeld] step ran. */
sealed interface StepSite {
    /** The handler of stream [id]. */
    @Value
    class Stream internal constructor(
        val id: Long,
    ) : StepSite

    /** The acceptor that takes each stream the peer opens. */
    data object Accepting : StepSite

    /** A server's offer of an established connection. */
    data object Offering : StepSite

    /**
     * A quick callback that runs on the connection's own thread (`receiveFrames`): it held that thread, and with it every
     * connection that thread serves.
     */
    data object LoopCallback : StepSite

    /** A block on the connection's dispatcher with no site of its own. */
    data object Unnamed : StepSite
}

/**
 * When a dispatcher step counts as held ([StepHeld]): [Over] a bound (100 ms by default), or [Allowed], never reported.
 * QUIC handler steps are timed today; TCP's after the TCP dispatcher lands.
 */
sealed interface SlowStep {
    /** A step that holds its thread longer than [bound] is reported. */
    @Value
    class Over private constructor(
        val bound: Duration,
    ) : SlowStep {
        /** What [of] made: the bound, or the refusal of one that is not positive. */
        sealed interface Made {
            /** [slowStep] is the bound asked for. */
            @Value
            class Ok(
                val slowStep: Over,
            ) : Made

            /** The bound was zero or below; [given] is what was asked for. [Allowed] reports none. */
            @Value
            class NotPositive(
                val given: Duration,
            ) : Made
        }

        companion object {
            /** The bound of [bound], or [Made.NotPositive]. */
            fun of(bound: Duration): Made = if (bound > Duration.ZERO) Made.Ok(Over(bound)) else Made.NotPositive(bound)

            internal fun fixed(bound: Duration): Over = Over(bound)
        }
    }

    /** No step is reported as held, however long. */
    data object Allowed : SlowStep
}

@InternalSocketApi
fun levelOf(end: End): Level =
    when (end) {
        is End.Threw, is End.Violated -> Level.Problem
        is End.Broke -> Level.Warning
        is End.PeerReset, is End.WeReset -> Level.Warning
        is End.PeerFinished, is End.PeerClosed, is End.WeFinished, is End.WeClosed -> Level.Info
    }
