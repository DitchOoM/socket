package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.DatagramReceived
import com.ditchoom.quic.DatagramSent
import com.ditchoom.quic.Dropped
import com.ditchoom.quic.NetworkTold
import com.ditchoom.quic.PathLabel
import com.ditchoom.quic.PathMoveStep
import com.ditchoom.quic.PathStepTaken
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.TimerFired
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.errorCode
import com.ditchoom.quic.quiche.core.life.flightCode
import com.ditchoom.quic.quiche.core.observe.ConnFacts
import com.ditchoom.quic.quiche.core.observe.DriverActions
import com.ditchoom.quic.quiche.core.observe.DriverCall
import com.ditchoom.quic.quiche.core.observe.FlightKind
import com.ditchoom.quic.quiche.core.observe.FlightRing
import com.ditchoom.quic.quiche.core.observe.GateState
import com.ditchoom.quic.quiche.core.observe.OpRecord
import com.ditchoom.quic.quiche.core.observe.OpTrail
import com.ditchoom.quic.quiche.core.observe.debug
import com.ditchoom.quic.quiche.core.observe.leveled
import com.ditchoom.quic.quiche.core.observe.pathLabel
import com.ditchoom.quic.quiche.core.path.NetworkChange
import com.ditchoom.quic.quiche.core.path.PathMark
import com.ditchoom.quic.quiche.core.sched.GateMove
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.toTracePath
import com.ditchoom.quic.quiche.trace.DatagramTrace
import com.ditchoom.quic.quiche.trace.TraceCapture
import com.ditchoom.quic.quiche.version
import com.ditchoom.trace.Evidence
import com.ditchoom.trace.FlightEvidence
import com.ditchoom.trace.FlightSide
import com.ditchoom.trace.TraceDirection
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * How many records a connection's flight recording holds, their payload kept in its loop's [FlightArena], and how many
 * operation stages its [OpTrail] holds: a few for each operation in flight, and the last ones' trails.
 */
internal class FlightSize private constructor(
    val records: Int,
    private val stages: Stages,
) {
    /** The trail's size follows the evidence of the time its connection is made. */
    constructor(records: Int) : this(records, Stages.ByEvidence)

    /** A trail of exactly [ops] stages. */
    constructor(records: Int, ops: Int) : this(records, Stages.Exactly(ops))

    private sealed interface Stages {
        data object ByEvidence : Stages

        class Exactly(
            val count: Int,
        ) : Stages
    }

    /** The stages the trail holds: read when a connection's flight is made, so a size made early follows the evidence of its time. */
    val ops: Int
        get() =
            when (stages) {
                is Stages.ByEvidence -> opRecordsNow()
                is Stages.Exactly -> stages.count
            }
}

/**
 * A connection's operation stages by default: 64, about six echoes' worth of reads and writes, enough to see what a connection did last
 * before it ended in somebody's app. 256 (about 25 echoes) where the flight recorder's evidence is kept (our tests and CI). Chosen when
 * the connection's trail is made and never grown; a recording says how many stages it holds (see [ConnFlight]).
 */
private const val OP_RECORDS = 64
private const val OP_RECORDS_KEPT = 256

private fun opRecordsNow(): Int =
    when (FlightEvidence.current()) {
        is Evidence.Off -> OP_RECORDS
        is Evidence.Keeping -> OP_RECORDS_KEPT
    }

/**
 * A connection's flight recorder. Every datagram in and out, and every network change the connection is told of
 * (written to a trace as a path-state line named for the change, such as `Rehomed`), is recorded on the hot path into a
 * preallocated ring, and its payload into the loop's shared [FlightArena], allocating nothing. The recording is written
 * in the trace grammar of [com.ditchoom.quic.quiche.trace.QuicTraceRecorder] (v1) only off that path: after a turn when
 * the connection's [TraceCapture] is on, and into any [TraceSink] on demand, so the existing trace tools and the
 * schedule replay read core recordings unchanged. A datagram whose payload other writes to the arena reached is still
 * written, as a [TraceEvent.DgramOverwritten] with its time, length and path. The stages of its callers' operations,
 * kept in its [OpTrail], are written among the records by time as [TraceEvent.Op]. Inside the connection only.
 */
@Confined
internal class ConnFlight(
    size: FlightSize,
    private val arena: FlightArena,
    peer: PeerKey,
    private val capture: TraceCapture,
    private val originNanos: Long,
    clock: LoopClock,
    /** What the connection tells its observer of what it records here; off, each place below reads one flag. */
    val facts: ConnFacts = ConnFacts.Off,
) {
    /** The peer's address as a fact names it, made on first use: a connection nobody watches never makes it. */
    private val peerLabelLazy: PathLabel by lazy(LazyThreadSafetyMode.NONE) { pathLabel(peer.version, peer.port, peer.hi, peer.lo) }

    fun peerLabel(): PathLabel = peerLabelLazy

    /** Any thread: the stages of the operations callers hand the connection, which this writes among its records. */
    val ops = OpLog(OpTrail(size.ops), clock)
    private val ring: FlightRing =
        when (capture) {
            is TraceCapture.Off -> FlightRing(size.records)
            is TraceCapture.On -> FlightRing(size.records, beforeOverwrite = ::keepOldest)
        }

    /** Where a caller inside the connection records its in-place sends' answers (`SendPort.sendInPlace`). */
    val sends: FlightRing get() = ring

    /** Where the parts that hand quiche the application's writes, a close and our ids record them. */
    val actions = DriverActions(ring)
    private val path = peer.toTracePath()
    private val peerId = ring.bindAddress(peer.version, peer.port, peer.hi, peer.lo)
    private val toTrace: TraceSink =
        when (capture) {
            is TraceCapture.Off -> TraceSink { }
            is TraceCapture.On -> TraceSink { capture.recorder.record(it) }
        }
    private val datagramTrace: DatagramTrace =
        when (capture) {
            is TraceCapture.Off -> DatagramTrace { _, _, _, _, _ -> }
            is TraceCapture.On -> capture.recorder.datagrams(peer)
        }
    private var traced = 0L
    private var opsTraced = 0L
    private var opsRead = 0L
    private val opRecords = ArrayList<OpRecord>()

    /** How often the time of a datagram's write is asked for. */
    val clockReads: ClockReads =
        when (capture) {
            is TraceCapture.Off -> ClockReads.Few
            is TraceCapture.On -> ClockReads.EachWrite
        }

    /** Whether its socket had room at the last look, as recorded. */
    private var room = GateState.Open

    /** The datagrams out since the last pass was recorded. */
    private var passOut = 0

    /** How the connection ended, as its trace line says it, once it has. */
    private var endLine: EndLine = EndLine.Running

    fun datagramIn(
        now: Nanos,
        bytes: NativeBytes,
        offset: Int,
        length: Int,
    ) {
        facts.debug { DatagramReceived(it, length.bytes, peerLabelLazy) }
        datagram(FlightKind.DatagramIn, now, bytes, offset, length)
    }

    fun datagramOut(
        now: Nanos,
        bytes: NativeBytes,
        offset: Int,
        length: Int,
    ) {
        passOut++
        facts.debug { DatagramSent(it, length.bytes, peerLabelLazy) }
        datagram(FlightKind.DatagramOut, now, bytes, offset, length)
    }

    /** The connection was told [change] of its network. */
    fun network(
        now: Nanos,
        change: NetworkChange,
    ) {
        facts.leveled(change.kind.level) { NetworkTold(it, change.kind) }
        ring.event(FlightKind.NetworkEvent, now.value, change.ordinal, 0, peerId, 0L, 0L)
    }

    /** A datagram of [length] bytes, for or from the address [family]/[port]/[hi]/[lo], was dropped for [why]. */
    fun dropped(
        now: Nanos,
        why: DropWhy,
        length: Int,
        family: Int,
        port: Int,
        hi: Long,
        lo: Long,
    ) {
        facts.leveled(why.reason.level) { Dropped(it, why.reason, length.bytes, pathLabel(family, port, hi, lo)) }
        ring.put(FlightKind.DatagramDropped, now.value, why.ordinal, ring.bindAddress(family, port, hi, lo), peerId, length, 0L, 0L)
    }

    /** The first datagram was stamped [offsetNanos] off the loop's clock at [now] (ahead when positive): another clock's. */
    fun pacingClockMismatch(
        now: Nanos,
        offsetNanos: Long,
    ) = ring.event(FlightKind.PacingClockMismatch, now.value, 0, 0, peerId, offsetNanos, 0L)

    /** The handshake completed as [outcome] says; written to a trace that is on, as a replay's handshake must start the same. */
    fun resumption(outcome: QuicResumptionOutcome) =
        when (capture) {
            is TraceCapture.Off -> Unit
            is TraceCapture.On ->
                when (outcome) {
                    is QuicResumptionOutcome.Resumed -> actions.call(DriverCall.Resumed, ops.now(), 0, 1L, 0L)
                    is QuicResumptionOutcome.FullHandshake -> actions.call(DriverCall.Resumed, ops.now(), 0, 0L, 0L)
                }
        }

    /** The connection's deadline fell due and quiche's timeout runs at [now]. */
    fun timerFired(now: Nanos) {
        facts.debug { TimerFired(it) }
        ring.event(FlightKind.TimerFire, now.value, 0, 0, peerId, 0L, 0L)
    }

    /**
     * A write-out pass ended as [wrote]: recorded after its datagrams, with how many, at the newest record's time. One that
     * wrote nothing and ended nothing is not, as every turn makes one, except in a trace: there a pass that found quiche dry
     * is recorded when anything was since the last such, because quiche does in it what a datagram read or a timeout left to do
     * (a PATH_CHALLENGE judged lost is asked again), and a replay without it does something else. A paced pass that wrote
     * nothing asked quiche nothing, and one that a full socket held back leaves quiche more to write.
     */
    fun passed(wrote: Wrote): Wrote {
        when (wrote) {
            Wrote.All -> if (passOut > 0 || (capture is TraceCapture.On && actedSinceDry())) pass(wrote)
            Wrote.Paced, Wrote.BatchFull, Wrote.SocketFull -> if (passOut > 0) pass(wrote)
            Wrote.ClockMismatch, Wrote.Refused, Wrote.DatagramRefused -> pass(wrote)
        }
        return wrote
    }

    /** Whether anything reached quiche since the pass that last left it dry: the records after it say so. */
    private fun actedSinceDry(): Boolean {
        var i = ring.size - 1
        while (i >= 0) {
            when (ring.kindAt(i)) {
                FlightKind.PassEnded -> return ring.subAt(i) != Wrote.All.ordinal
                FlightKind.DatagramIn, FlightKind.TimerFire, FlightKind.StreamWrite, FlightKind.CloseAsked, FlightKind.IdIssued,
                FlightKind.DriverCall,
                -> return true
                FlightKind.DatagramOut, FlightKind.TimerArm, FlightKind.OpSubmit, FlightKind.OpPark, FlightKind.OpWake,
                FlightKind.OpResume, FlightKind.OpComplete, FlightKind.OpEnd, FlightKind.NetworkEvent, FlightKind.QuichePathEvent,
                FlightKind.ConnEnd, FlightKind.DatagramDropped, FlightKind.PacingClockMismatch, FlightKind.HandOff,
                FlightKind.SendGate, FlightKind.Wake, FlightKind.CloseOwed, FlightKind.CloseOwedSplit, FlightKind.CloseAcks,
                FlightKind.CloseAcksCounts, FlightKind.HandlerHeld, FlightKind.HandlerMoved,
                -> i--
            }
        }
        return false
    }

    private fun pass(wrote: Wrote) {
        ring.put(FlightKind.PassEnded, ring.nanosAt(maxOf(ring.size - 1, 0)), wrote.ordinal, 0, 0, minOf(passOut, MAX_LENGTH), 0L, 0L)
        passOut = 0
    }

    /**
     * The loop sent the connection's output at [now] and left its socket standing at [state]: a move since the last look is
     * recorded, with the [held] datagrams of the send that found it. The loop's own ring has it too, but a trace of this
     * connection alone would show a full socket only as silence. Whether it had moved.
     */
    fun room(
        now: Nanos,
        state: GateState,
        held: Int,
    ): GateMove {
        if (state == room) return GateMove.Stood
        room = state
        ring.sendGate(now.value, state, held)
        return GateMove.Moved
    }

    /** A caller inside sent in place and its send recorded any move itself ([sends]): the socket stands at [state]. */
    fun roomRecorded(state: GateState) {
        room = state
    }

    /** The connection's path changed as [mark] says. */
    fun path(
        now: Nanos,
        mark: PathMark,
    ) {
        facts.leveled(PathMoveStep.entries[mark.ordinal].level) { PathStepTaken(it, PathMoveStep.entries[mark.ordinal]) }
        ring.event(FlightKind.QuichePathEvent, now.value, mark.ordinal, 0, peerId, 0L, 0L)
    }

    /** The connection ended as [end]: recorded with its codes, and written to the trace as an error line naming it. */
    fun ended(
        now: Nanos,
        end: ConnEnd,
    ) {
        endLine = EndLine.Ended(end.describe())
        ring.ended(now.value, end.flightCode(), end.errorCode())
    }

    /**
     * The connection ended: when [FlightEvidence] is keeping, the whole recording is handed to it while the payload is
     * still in the arena, and it turns it to text or events there. Costs one read when it is not.
     */
    fun keepEnded(
        role: QuicRole,
        end: ConnEnd,
    ) = when (FlightEvidence.current()) {
        is Evidence.Off -> Unit
        is Evidence.Keeping -> {
            val side =
                when (role) {
                    QuicRole.Client -> FlightSide.Client
                    QuicRole.Server -> FlightSide.Server
                }
            FlightEvidence.addEnded(side, end.describe(), end.inError()) { write(0L, it) }
        }
    }

    /** Whether anything keeps what a close leaves unacknowledged: an observer of the connection, its trace, or the test evidence. */
    fun keepsCloseAccount(): Boolean = facts.info || capture is TraceCapture.On || FlightEvidence.current() is Evidence.Keeping

    /** Writes what was recorded since the last call to the connection's trace, when the trace is on. */
    fun toTrace() =
        when (capture) {
            is TraceCapture.Off -> Unit
            is TraceCapture.On -> {
                traced = write(traced, toTrace, opsFrom = opsTraced)
                opsTraced = opsRead
                when (endLine) {
                    is EndLine.Ended -> capture.recorder.hurry()
                    EndLine.Running -> Unit
                }
            }
        }

    /** A turn may record more than the ring holds: what the trace does not have yet is written before it is gone. */
    private fun keepOldest() {
        if (ring.dropped >= traced) toTrace()
    }

    /** The newest record, seen at [now]. */
    fun tail(now: Nanos): FlightTail =
        when (val held = ring.size) {
            0 -> FlightTail.Empty
            else -> FlightTail.Last(ring.kindAt(held - 1), (now.value - ring.nanosAt(held - 1)).nanoseconds, held, ring.dropped)
        }

    /** Any thread: the operation stages the trail still holds, oldest first, read without the ring. */
    fun opsNow(): List<TraceEvent> {
        val records = ArrayList<OpRecord>()
        ops.trail.read(0L, records)
        return records.map(::opAt)
    }

    /** Writes every record the ring still holds into [sink]. */
    fun dump(sink: TraceSink) {
        write(0L, sink)
    }

    private fun datagram(
        kind: FlightKind,
        now: Nanos,
        bytes: NativeBytes,
        offset: Int,
        length: Int,
    ) {
        val at = arena.write(bytes, offset, length)
        ring.datagram(kind, now.value, length, 0, peerId, at, 0L)
        when (capture) {
            is TraceCapture.Off -> Unit
            // A trace that is on takes the datagram from its own bytes now: the arena is shared by the loop's
            // connections, and their writes may reach this payload before the turn ends.
            is TraceCapture.On -> {
                val total = ring.dropped + ring.size
                write(traced, toTrace, total - 1, opsTraced)
                opsTraced = opsRead
                datagramTrace.datagram(directionOf(kind), now.value - originNanos, bytes, offset, length)
                traced = total
            }
        }
    }

    /**
     * Writes the records from absolute record [from] up to [until], and the operation stages from [opsFrom] among them by
     * time; returns the absolute count written up to, and leaves in [opsRead] the stage written up to. Records and stages
     * that were overwritten before are said to be missing, each in a line of its own. A record whose second half is still
     * to come waits for it.
     */
    private fun write(
        from: Long,
        emit: TraceSink,
        until: Long = ring.dropped + ring.size,
        opsFrom: Long = 0L,
    ): Long {
        opRecords.clear()
        opsRead = ops.trail.read(opsFrom, opRecords)
        // A trail that overwrote its oldest stages says so, so a short trail is not read as a quiet connection.
        val stages = opsRead - opsFrom
        if (stages > opRecords.size) {
            val at = if (opsFrom == 0L || opRecords.isEmpty()) Duration.ZERO else (opRecords.first().nanos - originNanos).nanoseconds
            emit.emit(TraceEvent.Drop(at, OP_TRAIL_TYPE, trailNote(opRecords.size, stages)))
        }
        var op = 0
        val oldest = ring.dropped
        val total = if (until > maxOf(from, oldest) && ring.isFirstHalf((until - 1 - oldest).toInt())) until - 1 else until
        if (oldest > from) emit.emit(TraceEvent.Drop(sinceOrigin(0), FLIGHT_RING_TYPE, ringNote(until - oldest, until - from)))
        for (n in maxOf(from, oldest) until total) {
            val i = (n - oldest).toInt()
            while (op < opRecords.size && opRecords[op].nanos <= ring.nanosAt(i)) emit.emit(opAt(opRecords[op++]))
            val at = sinceOrigin(i)
            val kind = ring.kindAt(i)
            ring.emitLine(kind, i, at, endLine, emit) {
                val length = ring.lengthAt(i)
                when (val read = arena.hex(ring.aAt(i), length)) {
                    is ArenaRead.Hex -> emitDatagram(kind, i, length, read.text, emit)
                    is ArenaRead.Overwritten -> emit.emit(TraceEvent.DgramOverwritten(at, directionOf(kind), length.bytes, path))
                }
            }
        }
        while (op < opRecords.size) emit.emit(opAt(opRecords[op++]))
        return total
    }

    private fun opAt(record: OpRecord) = opEvent(record, (record.nanos - originNanos).nanoseconds)

    private fun directionOf(kind: FlightKind) = if (kind == FlightKind.DatagramOut) TraceDirection.Out else TraceDirection.In

    private fun sinceOrigin(i: Int) = (ring.nanosAt(i) - originNanos).nanoseconds

    private fun emitDatagram(
        kind: FlightKind,
        i: Int,
        length: Int,
        hex: String,
        emit: TraceSink,
    ) {
        val t = sinceOrigin(i)
        emit.emit(
            if (kind == FlightKind.DatagramOut) {
                TraceEvent.DgramOut(t, length.bytes, path, hex)
            } else {
                TraceEvent.DgramIn(t, length.bytes, path, hex)
            },
        )
    }

    private companion object {
        /** The most a record's 16-bit length field holds. */
        const val MAX_LENGTH = 0xFFFF
    }
}

/**
 * Whether the connection's end is a failure, whose recording a limit on what a test keeps never drops. A close that
 * carries an error follows the error it carries: a transport error or a TLS alert (either side's) is a failure, [QuicError.NoError]
 * is not, and a peer's application close is one when its code is not zero. Every other end is a failure unless it is one nobody
 * asked for a verdict on: the loop or server being stopped, a connection freed before it ended, quiche naming neither side.
 */
internal fun ConnEnd.inError(): Boolean =
    when (this) {
        is ConnEnd.ByPeerTransport -> error !is QuicError.NoError
        is ConnEnd.ByLocal -> error !is QuicError.NoError
        is ConnEnd.ByPeerApplication -> code.value != 0L
        is ConnEnd.ServerClosed, is ConnEnd.ServerClosedUnsettled, is ConnEnd.LoopStopped,
        is ConnEnd.NoErrorRecorded, is ConnEnd.Released,
        -> false
        is ConnEnd.IdleTimeout, is ConnEnd.HandshakeTimedOut, is ConnEnd.NeverSent,
        is ConnEnd.HandshakeSendRefused, is ConnEnd.ServerCertificateRefused, is ConnEnd.AccessDenied, is ConnEnd.SocketFailed,
        is ConnEnd.ProcessingFailed, is ConnEnd.CallerFailed, is ConnEnd.LoopFailed, is ConnEnd.NetworkLost, is ConnEnd.LocalAddressGone,
        is ConnEnd.NoWayBack, is ConnEnd.NoUsablePath, is ConnEnd.EarlyDataRejected,
        -> true
    }

/** The type of the note a recording carries when its ring overwrote records: it is not the whole connection, whatever its edition says. */
internal const val FLIGHT_RING_TYPE = "flight-ring"

/** What a recording says when its ring overwrote records: how many it holds of how many were recorded. */
internal fun ringNote(
    held: Long,
    recorded: Long,
): String = "the flight ring holds the last $held of $recorded records; earlier ones were overwritten"

/** The type of the note a recording carries when its operation trail overwrote stages. */
internal const val OP_TRAIL_TYPE = "op-trail"

/** What a recording says when its operation trail overwrote stages: how many it holds of how many were recorded. */
internal fun trailNote(
    held: Int,
    recorded: Long,
): String = "the operation trail holds the last $held of $recorded stages; earlier ones were overwritten"

/** Whether a write reads the clock for each datagram that may be paced, or only where its departure lies far off. */
internal enum class ClockReads { Few, EachWrite }
