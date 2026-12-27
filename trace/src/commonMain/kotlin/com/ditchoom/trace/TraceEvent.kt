@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.trace

import com.ditchoom.address.IpFamily
import com.ditchoom.buffer.ByteCount
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.outcome.Value
import com.ditchoom.trace.net.TracedCapability
import com.ditchoom.trace.net.TracedNetworkState
import com.ditchoom.trace.osnet.OsNetworkFacts
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlin.time.Duration
import com.ditchoom.transport.Liveness as TransportLiveness

/**
 * A network path's identity as it appears in a trace — the neutral projection of the quiche-side
 * `PathKey` (family / port / raw address bits). Defined here in the transport-neutral `:testkit`
 * so the trace model stays free of the quiche backend: the recorder maps `PathKey → TracePath` at its
 * `UdpChannel` choke point, one module downstream. Byte order of [hi]/[lo] is unspecified (a path is only ever
 * compared, never reconstructed), mirroring the source type.
 */
@Value
class TracePath(
    val family: IpFamily,
    val port: Int,
    val hi: Long,
    val lo: Long,
)

/**
 * A per-path quiche stats snapshot as it appears in a trace — the neutral projection of the
 * quiche-side `QuicPathStats` (same 18 fields, same declaration order). Kept in `:testkit` so
 * the trace model has no compile dependency on the quiche backend; the recorder maps
 * `QuicPathStats → TracePathStats` at its `stats()` choke point.
 */
@Value
class TracePathStats(
    /** Raw `validation_state` (ssize_t) — quiche's path validation progress. */
    val validationState: Long,
    /** Whether this path is active. */
    val active: Boolean,
    /** QUIC packets received on this path. */
    val recv: Long,
    /** QUIC packets sent on this path. */
    val sent: Long,
    /** QUIC packets lost on this path. */
    val lost: Long,
    /** Sent QUIC packets with retransmitted data on this path. */
    val retrans: Long,
    /** Times the PTO (probe timeout) fired — the normalized loss-event metric. */
    val totalPtoCount: Long,
    /** Estimated round-trip time of the path. */
    val rtt: Duration,
    /** Minimum observed round-trip time. */
    val minRtt: Duration,
    /** Maximum observed round-trip time; zero before the first sample. */
    val maxRtt: Duration,
    /** Estimated round-trip time variation. */
    val rttvar: Duration,
    /** Congestion window, bytes. */
    val cwnd: Long,
    /** Bytes sent on this path. */
    val sentBytes: ByteCount,
    /** Bytes received on this path. */
    val recvBytes: ByteCount,
    /** Bytes lost on this path. */
    val lostBytes: ByteCount,
    /** Stream bytes retransmitted on this path. */
    val streamRetransBytes: ByteCount,
    /** Current PMTU for the path. */
    val pmtu: ByteCount,
    /** Most recent delivery-rate estimate, bytes/s. */
    val deliveryRate: Long,
)

/**
 * What woke a migration: the platform naming another link, the active path going silent, or the
 * scheduled ask of the default link while the connection is on its standby link.
 */
enum class TraceMigrationTrigger { LinkChanged, PathStoppedAnswering, ReturnFromStandby }

/** How a migration attempt ended. */
enum class TraceMigrationOutcome {
    Succeeded,
    ServerConnection,
    PolicyForbids,
    PeerForbids,
    BackendCannotMigrate,
    ConnectionClosed,
    HandshakeNotConfirmed,
    EndpointNotSelectable,
    AlreadyInProgress,
    NoSpareConnectionId,
    LocalPathUnavailable,
    LocalPathOpenTimedOut,
    ProbeRejected,
    PathNotValidated,
    SwitchRejected,
}

/** Which way a datagram crossed this endpoint: arrived, or sent. */
enum class TraceDirection { In, Out }

/** Where a silent run stands: no run, growing, or verdict published. */
enum class TraceSilencePhase { None, Building, Declared }

/**
 * One recorded trace event — the typed form of a `v1` trace line (grammar: `QuicTraceRecorder`).
 * [emit][TraceSink.emit] carries these directly; [toString] renders the `v1` line and the companion
 * [parse]/[parseAll] decode it back, so `parse(e.toString()) == e` holds for every variant.
 *
 * Two roles, mirroring RFC_DETERMINISTIC_SIMULATION.md §2:
 *  - **Input events** ([DgramIn], [Error], [Net], [NetGap], [NetCapability], [OsNet], [Liveness]) are replayable — the
 *    fixture codegen turns them into a `simFixture` timeline injected through the deterministic
 *    seams, and the round-trip bar holds exactly.
 *  - **Observations** ([DgramOut], [State], [PathState], [Stats]) are the golden trajectory —
 *    never injected, only compared. [State]/[PathState] deliberately carry the *rendered* state
 *    (name + detail strings), not the sealed phase type, because replay asserts them
 *    structurally (Tier A: a stub cannot re-decrypt field ciphertext, so byte-exact state equality
 *    is not the contract — trajectory shape is).
 *
 * All variants are value types with structural equality; [at] is an **offset** from the recorder's
 * single `DriverClock` origin, not a wall-clock instant — the recorder's clock seam is `() -> Duration`
 * precisely so live capture and `runTest` virtual time are the same code path, and so a committed
 * fixture does not churn its timestamps on every re-record. [State.name]/[Error.type] carry
 * **qualified** class names (`::class.qualifiedName`), not `simpleName`, so an obfuscated
 * Android-release trace can be retraced against R8's `mapping.txt` — the crash-reporter model (verbose
 * FQNs on readable platforms are accepted; only Android release obfuscates).
 */
sealed interface TraceEvent {
    /**
     * Offset from the recorder's clock origin (one clock per RFC §5) — a [Duration], not an `Instant`,
     * because virtual time has no epoch. Rendered on the wire as whole nanoseconds.
     */
    val at: Duration

    /** The driver sent a UDP datagram at the `UdpChannel` seam. Observation. */
    @Value
    class DgramOut(
        override val at: Duration,
        val len: ByteCount,
        val path: TracePath?,
        val payloadHex: String,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /** A UDP datagram arrived at the `UdpChannel` seam. Input event (replay: `datagramIn`). */
    @Value
    class DgramIn(
        override val at: Duration,
        val len: ByteCount,
        val path: TracePath?,
        val payloadHex: String,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * A datagram that crossed the `UdpChannel` seam in [direction], recorded with its time, length and path, whose
     * payload a flight recorder's shared payload memory overwrote before the trace was written. Observation: with no
     * bytes there is nothing to inject or match, so replay reads it as a recording it cannot rebuild.
     */
    @Value
    class DgramOverwritten(
        override val at: Duration,
        val direction: TraceDirection,
        val len: ByteCount,
        val path: TracePath?,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * Bytes quiche delivered to this endpoint that the application will never receive (STREAM_LOSS).
     *
     * WHY this exists: by the time the transport hands a chunk up, quiche has already advanced the
     * stream's receive offset and credited flow control for it, so the peer will never resend — a
     * chunk released without being delivered is a PERMANENT hole in the stream. A silent release site
     * can only ever be seen from the far end, as an application-level ledger noticing bytes that never
     * came back.
     *
     * This makes the loss self-reporting at the moment and place it happens. It is deliberately
     * recorded even where the release is *correct* (the reader closed the stream, so queued chunks
     * must be freed rather than leaked): "correct to release" and "the application did not get these
     * bytes" are different statements, and only the second one explains a short stream.
     *
     * [cause] is a frozen v1 wire token, translated from a sealed type at the recorder — the same
     * boundary discipline [PathState] uses, so the driver can reshape its model without invalidating
     * a recorded trace.
     */
    @Value
    class StreamLoss(
        override val at: Duration,
        val streamId: Long,
        val bytes: ByteCount,
        val cause: String,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * A connection's phase change. [name] is the phase's **qualified** class name
     * (`…ConnectionPhase.Handshaking`, `.Established`, `.Closed`); [detail] carries the
     * state's payload rendered one-line (negotiated ALPN, typed close reason via
     * `QuicError.describe()`), or `null`. Observation.
     */
    @Value
    class State(
        override val at: Duration,
        val name: String,
        val detail: String?,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * A migration/path transition: [phase] is the v1 wire token for the producer's path state
     * (`None`/`Probing`/`Validated`/`Migrated`/`Failed`), and [local] the endpoint that
     * state names (`- 0` on the wire when it names none). Deliberately a token rather than the producer's type:
     * the recorder translates at its boundary, so the producer's path model can be reshaped without
     * invalidating a single recorded trace. Observation.
     */
    @Value
    class PathState(
        override val at: Duration,
        val phase: String,
        val local: LocalAddress,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * A typed error surfaced at a recorded choke point ([type] = the throwable's or `QuicError`'s
     * **qualified** class name — errors stay typed, never bare strings; [message] is diagnostic
     * detail, newlines flattened to spaces). Input event (replay: injected socket fault).
     */
    @Value
    class Error(
        override val at: Duration,
        val type: String,
        val message: String,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * A datagram the endpoint dropped on purpose, for a reason that is part of normal operation — a late
     * packet for a connection that has just closed. [type] is the reason's **qualified** class name,
     * typed like [Error]'s; [message] is diagnostic detail. Kept apart from [Error] so an expected drop is
     * never read as a failure. Observation: it records this endpoint's disposition of a datagram.
     */
    @Value
    class Drop(
        override val at: Duration,
        val type: String,
        val message: String,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /** An auto-migration attempt, the trigger that woke it, and how it ended. Observation. */
    @Value
    class Migration(
        override val at: Duration,
        val trigger: TraceMigrationTrigger,
        val attempt: Int,
        val outcome: TraceMigrationOutcome,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * A transition of the driver's silent-run tally, the state behind the data-plane migration
     * trigger. [expiries] and [elapsed] are the two quantities the threshold is a conjunction of.
     * Observation.
     */
    @Value
    class Silence(
        override val at: Duration,
        val phase: TraceSilencePhase,
        val expiries: Long,
        val elapsed: Duration,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /** A quiche path-stats snapshot ([TracePathStats]), polled on the driver's timer wake. Observation. */
    @Value
    class Stats(
        override val at: Duration,
        val stats: TracePathStats,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * A `NetworkMonitor.state` emission — the whole [TracedNetworkState], identity included. Input event.
     *
     * One variant for the whole state, not one per field: two independently-stamped streams collected
     * by two collectors interleave by scheduling rather than by time, so an earlier reachability line
     * can land *after* a later identity line. One flow means one collector, so the stream is monotonic
     * by construction rather than by discipline (RFC_NETWORK_REACHABILITY §1.2 / §7).
     */
    @Value
    class Net(
        override val at: Duration,
        val state: TracedNetworkState,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * [dropped] platform observations were lost before the [Net] that follows this line — the recorded
     * form of an `ObservationSequence` gap. Input event.
     *
     * **It precedes the [Net] it modifies**: dropped observations happened, *then* this state was seen.
     * A recorded burst deep enough to overrun the relay's `DROP_OLDEST` buffer would otherwise read back
     * as a quiet network — the failure mode a live subscriber can already detect
     * (`ObservationSequence.droppedSince`) and a recorded artifact otherwise
     * cannot.
     *
     * **A new sealed case rather than a field on [Net]**, for two reasons that both cut this way:
     *  - [isInput]'s exhaustive `when` is the safety net that forces every call site over the hierarchy
     *    to be re-examined when the model grows. Widening [Net] with a count compiles with *zero*
     *    changes anywhere and nothing would force `networkMonitorScriptFromTrace`, the fixture codegen,
     *    or any downstream projection to be revisited. A new case makes the compiler do that work.
     *  - The pairing hazard a separate marker normally carries — another tap writing between this line
     *    and the [Net] it belongs to on a shared sink — does not exist here.
     *    `networkMonitorScriptFromTrace` filters to the network events *before* pairing, and the
     *    recorder's single collector emits this and its [Net] consecutively in program order, so their
     *    relative order within that filtered subsequence survives any interleaved QUIC lines. Pairing by
     *    matching [at] offsets, which would have to break ties, is never needed.
     *
     * [dropped] is always `> 0` — enforced, not just described. A `NetGap(_, 0)` would be a line
     * claiming a gap of nothing, which is exactly the "confirmed zero" this event's absence exists to
     * avoid: an intact stream writes no line at all, so an old trace (no gap lines) and a gap-free new
     * one mean the same thing. Enforcing it here puts the failure at the closest door — a hand-edited
     * `NET_GAP 0` (or negative) trace dies at decode, not later inside script construction or replay.
     */
    @Value
    class NetGap(
        override val at: Duration,
        val dropped: Long,
    ) : TraceEvent {
        init {
            require(dropped > 0) { "NetGap.dropped must be positive, was $dropped — an intact stream writes no line at all" }
        }

        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * What the **OS** said about the device's network at this instant — the radio, the links and
     * their addresses, beside the ladder rung [Net] carries. Input event.
     *
     * [Net] records how far the monitor said traffic reaches; this records *why it said that*. Without
     * it, airplane mode, a missing SIM, a SIM registered on a roaming carrier with no data bearer, and
     * a basement all reduce to the same `Offline`, and nothing in a walk says whether the device had
     * IPv6 at all. See [OsNetworkFacts].
     *
     * Written by the walk probe, once per **change**, rather than by the driver's monitor collector:
     * it is one device-wide fact, and a probe holding several connections at once would otherwise
     * record N copies of it that could disagree. It is an input rather than an observation because it
     * describes the environment the endpoint was in, not what the endpoint did — but no deterministic
     * seam consumes it, so replay carries it through (`TraceToFixture.window`) and never injects it,
     * exactly as [NetCapability] and [NetGap] are carried and not fired.
     */
    @Value
    class OsNet(
        override val at: Duration,
        val facts: OsNetworkFacts,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * The recorded monitor's [TracedCapability]. Input event, emitted **once**, at the instant the
     * recorder subscribes.
     *
     * Capability is constant for a monitor's lifetime, so it is not re-recorded — but it has to be in the
     * trace at all, because replay reconstructs a `ScriptedNetworkMonitor` that validates every scripted
     * state against its declared capability. Without this line a replayed fixture would have to be handed
     * a capability by the test author, who can get it wrong and silently weaken that check.
     */
    @Value
    class NetCapability(
        override val at: Duration,
        val capability: TracedCapability,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /** A liveness probe outcome (via `QuicTraceRecorder.wrap`). Input event. */
    @Value
    class Liveness(
        override val at: Duration,
        val result: TransportLiveness.Result,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * This connection asked for a qlog at [path] and the QUIC engine in this process has none: the shipped library is built
     * without qlog, and only the diagnostic library writes one. Said as what it is, apart from [QlogRefused] (qlog exists, one
     * path could not be opened), so a capture that expected frame-level evidence finds the reason it has none. Never fatal to
     * the connection. Observation: a fact about this build, not a network input replay can inject.
     */
    @Value
    class QlogUnavailable(
        override val at: Duration,
        val path: FilePath,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * quiche refused to open this connection's qlog at [path] — `create_new` found a file already
     * there, or a missing directory. Diagnostics only, never fatal to the connection: without this
     * line a refused qlog is silent past a console print, so a walk's replay trace is the only
     * durable record that a connection ran with no frame-level capture. Observation: it describes
     * what this endpoint's own filesystem did, not a network input replay can inject.
     */
    @Value
    class QlogRefused(
        override val at: Duration,
        val path: FilePath,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * quiche could not open the file this connection's TLS traffic secrets were to be appended to, at
     * [path]. Never fatal to the connection; the walk's datagrams stay undecryptable outside this
     * library. Observation, for the same reason as [QlogRefused].
     */
    @Value
    class TrafficSecretsRefused(
        override val at: Duration,
        val path: FilePath,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * This endpoint's timer fell due and quiche's timeout ran, at the time its host got to it, which a loaded host
     * reaches late. Observation: what this endpoint's host did; a schedule replay fires the replayed endpoint's
     * timers at these times instead of when they fall due.
     */
    @Value
    class TimerFired(
        override val at: Duration,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * One stage of an operation a caller handed this endpoint's connection: [stage] is the stage's wire token
     * (`SUBMITTED`, `PARKED`, `WOKEN`, `RESUMED`, `COMPLETED`, `ENDED`), [operation] the operation's kind (`Read`, `Write`,
     * ...) and [id] its id within the connection, so one operation's stages join. [streamId] is its stream, 0 for an
     * operation of the connection. [detail] is the stage's own token (where a submit went, which thread woke or resumed,
     * the outcome, why it ended) and [value] its number (a park's bound in nanoseconds, a completion's bytes).
     * Tokens, like [PathState.phase], so the producer's types can be reshaped without invalidating a trace.
     * Observation: what this endpoint's own callers and threads did; replay neither injects nor matches it.
     */
    @Value
    class Op(
        override val at: Duration,
        val stage: String,
        val operation: String,
        val id: Int,
        val streamId: Long,
        val detail: String,
        val value: Long,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * One datagram this endpoint's socket was asked to take, at the time the socket answered: [outcome] is the
     * answer's token (`Sent`, or the refusal's, such as `WouldBlock`), [heldFor] how long the datagram had waited in
     * its send batch since its connection wrote it, and [tag] its last eight bytes (its AEAD tag), which end the
     * payload of the `DGRAM_OUT` it is, or [HandOffTag.Unknown] when they are not a tag (a datagram padded after its
     * last packet ends in zeros). A datagram refused and sent later has one line per answer. Observation.
     */
    @Value
    class HandOff(
        override val at: Duration,
        val len: ByteCount,
        val outcome: String,
        val heldFor: Duration,
        val tag: HandOffTag,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * The socket's send gate moved: [state] `Full` when it refused a datagram for want of room, `Open` when it took
     * one again; [pending] is how many datagrams the refused or taking send held. Observation.
     */
    @Value
    class SendGate(
        override val at: Duration,
        val state: String,
        val pending: Int,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * The event loop's wait for its sockets returned, for [cause] (`Readable`, `Writable`, `Woken`, `Deadline`),
     * after waiting [waited]. Observation.
     */
    @Value
    class Wake(
        override val at: Duration,
        val cause: String,
        val waited: Duration,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * This endpoint offered quiche [offered] bytes of stream [streamId], [end] `More` or `Finish`, and quiche took [taken]
     * (its error code when negative): the application's write, where the connection handed it to quiche. A recording's
     * replay hands its endpoint the same write at the same place in its order. Observation.
     */
    @Value
    class StreamWrite(
        override val at: Duration,
        val streamId: Long,
        val offered: Int,
        val taken: Int,
        val end: String,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * This endpoint asked quiche to close the connection with [code], in [space] (`Transport` or `Application`).
     * Observation; a recording's replay closes its endpoint at the same place in its order.
     */
    @Value
    class CloseAsked(
        override val at: Duration,
        val space: String,
        val code: Long,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * One write-out pass of this endpoint's connection: quiche wrote [datagrams] datagrams (its `DGRAM_OUT` lines, just
     * before this one), then the pass ended for [ended] (`All` when quiche had nothing more to send, `Paced` when its
     * pacer held the rest). Stamped with the time of the record before it. Observation.
     */
    @Value
    class Pass(
        override val at: Duration,
        val datagrams: Int,
        val ended: String,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * This endpoint handed quiche one more connection id of its own for the peer, taken as sequence number [seq];
     * [atLimit] says what quiche was told to do at the peer's limit (`Refuse`, or `PushOut` to retire the oldest).
     * Observation.
     */
    @Value
    class IdIssued(
        override val at: Duration,
        val seq: Long,
        val atLimit: String,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * Another call that changes this endpoint's quiche connection, or a value its handshake started from: [call] is its
     * token (`Ping`, `ProbeNow`, `PathProbed`, `StreamRead`, ...; the core's `DriverCall` says what each number is),
     * [path] the path it concerns, numbered in the order this endpoint first used them, 0 for the first and for a call that
     * concerns none, and [a] and [b] its numbers. A path is never named by its address here. Observation; a recording's
     * replay makes the same call at the same place in its order.
     */
    @Value
    class DriverCall(
        override val at: Duration,
        val call: String,
        val path: Int,
        val a: Long,
        val b: Long,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * One stream's send side as the peer had acknowledged it at [moment] (`CloseIssued`: as the close was handed to quiche;
     * `Ended`: as the connection ended): [written] bytes the application wrote, [sent] of them in a packet, [acked] acknowledged
     * as a contiguous prefix. Only a stream with something unacknowledged has one. Observation.
     */
    @Value
    class StreamOwed(
        override val at: Duration,
        val moment: String,
        val streamId: Long,
        val written: Long,
        val sent: Long,
        val acked: Long,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * A close was handed to quiche: [ackInClose] says whether its packet holds an ACK (`NoneInClosePacket`,
     * `HandshakePacketsOnly`), [packetNumbers] whether each side's largest acknowledged packet number is read (`NotVisible`),
     * and quiche's packet counts at that moment. Observation.
     */
    @Value
    class AcksAtClose(
        override val at: Duration,
        val ackInClose: String,
        val packetNumbers: String,
        val packetsSent: Long,
        val packetsReceived: Long,
        val packetsLost: Long,
        val bytesAcked: Long,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * A line whose [kind] this reader does not know, from a newer recorder: [fields] is the rest of it, as written, so the event
     * writes the same line back. It is never dropped in silence: how many of them a trace holds says how much of it was not read,
     * and a replay, which cannot tell whether one was an input, refuses a trace with any. Only [parse] makes one. Observation.
     */
    @Value
    class Unrecognized internal constructor(
        override val at: Duration,
        val kind: String,
        val fields: String,
    ) : TraceEvent {
        override fun toString(): String = encodeTraceLine(this)
    }

    /**
     * True for the replayable input-event subset (RFC §2), false for observations.
     *
     * The exhaustive `when` is load-bearing, not stylistic: it is what makes adding a variant a
     * compile error at every projection that has to decide about it, which is why [NetGap] shipped as
     * its own case instead of a field on [Net].
     */
    val isInput: Boolean
        get() =
            when (this) {
                is DgramIn, is Error, is Net, is NetGap, is NetCapability, is OsNet, is Liveness -> true
                // StreamLoss is an OBSERVATION: it records what this endpoint did with bytes it had
                // already received. Replay drives the transport from the far side, so feeding one back
                // in would be replaying our own reaction, not the input that caused it. QlogRefused is
                // the same shape: a local filesystem fact, not something the far side caused.
                // DgramOverwritten carries no bytes, so even an arrival has nothing to inject.
                is DgramOut, is DgramOverwritten, is State, is PathState, is Stats, is StreamLoss, is Migration, is Silence,
                is QlogRefused, is QlogUnavailable, is TrafficSecretsRefused, is Drop, is TimerFired, is Op, is HandOff, is SendGate,
                is Wake, is StreamWrite, is CloseAsked, is Pass, is IdIssued, is StreamOwed, is AcksAtClose,
                is DriverCall, is Unrecognized,
                -> false
            }

    /**
     * Decodes `v1` trace lines back into typed [TraceEvent]s — the exact inverse of [toString],
     * kept next to it so the two can never drift. `parse(e.toString()) == e` for every variant; the
     * fixture codegen consumes the [isInput] subset.
     */
    companion object {
        /**
         * Decode one line; one of a kind this reader does not know is an [Unrecognized]. Throws [IllegalArgumentException] on a
         * malformed or unknown-version line.
         */
        fun parse(line: String): TraceEvent = decodeTraceLine(line)

        /** Decode a whole trace (one event per line; blank lines skipped), preserving order. */
        fun parseAll(lines: List<String>): List<TraceEvent> = lines.filter { it.isNotBlank() }.map { decodeTraceLine(it) }

        /** Decode a whole trace from newline-joined text. */
        fun parseAll(text: String): List<TraceEvent> = parseAll(text.lines())
    }
}

/**
 * What names a datagram in a [TraceEvent.HandOff]: its last eight bytes in hex ([Known], which two recordings of the
 * same datagram share), or nothing that tells it from another ([Unknown]): a datagram that is not told apart by it,
 * so a reader never takes two of them for one.
 */
sealed interface HandOffTag {
    /** The datagram's last eight bytes, as sixteen lower-case hex digits. */
    @Value
    class Known(
        val hex: String,
    ) : HandOffTag {
        override fun toString(): String = hex
    }

    /** The last eight bytes are not a tag: they are zeros, as padding after the last packet leaves them. */
    data object Unknown : HandOffTag {
        override fun toString(): String = UNKNOWN_TEXT
    }

    companion object {
        /** How a recording writes [Unknown]. */
        const val UNKNOWN_TEXT = "unknown"

        private const val ZERO_TAG = "0000000000000000"

        /**
         * The tag a recording's text names: [UNKNOWN_TEXT], or hex. An all-zero tag is [Unknown] too, which is what old
         * recordings wrote for it, before a tag could say it was not one.
         */
        fun of(text: String): HandOffTag = if (text == UNKNOWN_TEXT || text == ZERO_TAG) Unknown else Known(text)
    }
}
