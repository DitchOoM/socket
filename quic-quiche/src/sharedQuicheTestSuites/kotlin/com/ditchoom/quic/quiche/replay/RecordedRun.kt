package com.ditchoom.quic.quiche.replay

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.PacketNumber
import com.ditchoom.quic.quiche.PairOpening
import com.ditchoom.quic.quiche.PairSession
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuichePairByHand
import com.ditchoom.quic.quiche.ResetToken
import com.ditchoom.quic.quiche.core.conn.FLIGHT_RING_TYPE
import com.ditchoom.quic.quiche.core.conn.PtoRule
import com.ditchoom.quic.quiche.core.observe.CLAIM_ENDED
import com.ditchoom.quic.quiche.core.observe.DriverCall
import com.ditchoom.quic.quiche.trace.Losses
import com.ditchoom.trace.TraceEvent
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds

/**
 * One connection as both of its ends recorded it, each end as what its driver did to its quiche connection in the order
 * it did it, on its own clock: what [replayRecording] puts a fresh quiche pair through. Nothing here is a time on the
 * other end's clock, and nothing is modelled: a datagram one end reads is the one the other end's quiche wrote.
 */
internal class RecordedRun(
    val name: String,
    val alpn: String,
    val client: RecordedEnd,
    val server: RecordedEnd,
    val opening: PairOpening = PairOpening.Plain,
    val clientInitial: ClientInitial = ClientInitial.Unrecorded,
    val serverFlight: ServerFlight = ServerFlight.Unrecorded,
)

/** The server's first flight, all it wrote before the client's second datagram: how long its Handshake packets are, without the padding beside them. */
internal sealed interface ServerFlight {
    data object Unrecorded : ServerFlight

    data class Of(
        val bytes: Int,
    ) : ServerFlight

    companion object {
        fun of(datagrams: List<ByteArray>): ServerFlight {
            val packets = datagrams.flatMap(::packetSpans).filter { it.kind == PacketKind.Handshake }
            return if (packets.isEmpty()) Unrecorded else Of(packets.sumOf { it.until - it.from })
        }
    }
}

/**
 * The packet that opens the client's first datagram, which is always 1200 bytes long: how long it is without the padding after it says whether the
 * client offered a ticket, also where the server declined it and the recording says that the handshake resumed nothing.
 */
internal sealed interface ClientInitial {
    data object Unrecorded : ClientInitial

    data class Of(
        val bytes: Int,
    ) : ClientInitial

    companion object {
        fun of(datagram: ByteArray): ClientInitial =
            packetSpans(datagram).firstOrNull { it.kind == PacketKind.Initial }?.let { Of(it.until - it.from) } ?: Unrecorded
    }
}

/** One end of a [RecordedRun]. */
internal class RecordedEnd(
    val role: QuicRole,
    val transport: TransportSetup,
    /** In the order the end's connection took them, up to its end. */
    val actions: List<EndAction>,
    /** How the end's connection stood when its recording stopped. */
    val end: RecordedEnding,
    /** Whether the application's reads are among [actions], or an end reads what arrived as soon as it did. */
    val reads: AppReads = AppReads.OnArrival,
    /** Where the passes that found quiche dry come from. */
    val dryPasses: DryPasses,
)

/** Whether a recording holds the passes that found quiche dry. Placed by rule they can be in the wrong place on a busy connection. */
internal enum class DryPasses { Recorded, PlacedByRule }

/** What a recording says of what its application read: each read, or nothing, as those made before reads were recorded. */
internal enum class AppReads { Recorded, OnArrival }

/** How a recorded end's connection stood when its recording stopped. */
internal sealed interface RecordedEnding {
    data object Open : RecordedEnding

    data object ClosedLocally : RecordedEnding

    data object ClosedByPeer : RecordedEnding

    /** It recorded another end: [detail] is the recorded state's text. */
    data class Otherwise(
        val detail: String,
    ) : RecordedEnding
}

/** Which datagram an end's quiche read. */
internal sealed interface Origin {
    /** The other end's datagram number [ordinal], counted in the order its quiche wrote them. */
    data class Wrote(
        val ordinal: Int,
    ) : Origin

    /** A datagram the other end's quiche never wrote in its recording, such as one sent after its end: not replayed. */
    data object Unwritten : Origin

    /**
     * A datagram past the end of the other end's file, which stops with its connection open: its process was ended, and the
     * lines it had not written yet are lost. Nothing after it can be replayed.
     */
    data object PastTheFile : Origin
}

/** One thing an end's driver did to its quiche connection, at [at] on its own clock. */
internal sealed interface EndAction {
    val at: Duration

    /** quiche read the datagram [from], which arrived on this end's path [on]. */
    data class Read(
        override val at: Duration,
        val from: Origin,
        val on: Int = 0,
    ) : EndAction

    /** quiche wrote this end's datagram number [ordinal], [length] bytes coalescing [shape]. */
    data class Wrote(
        override val at: Duration,
        val ordinal: Int,
        val shape: List<PacketKind>,
        val length: Int,
        /** This end's path it left on. */
        val on: Int = 0,
        /** The most bytes it was allowed. */
        val room: Int = QuichePairByHand.MAX_DATAGRAM,
        /** Whether quiche skipped a packet number for it. */
        val number: PacketNumber = PacketNumber.AsDrawn,
        /** What the recording says of its pacer's hold. */
        val hold: PacerHold = PacerHold.Unrecorded,
    ) : EndAction

    /** quiche wrote a datagram for a path no socket held any more: it went nowhere. */
    data class WroteNowhere(
        override val at: Duration,
    ) : EndAction

    /** A write-out pass ended with quiche having nothing more to send. */
    data class Drained(
        override val at: Duration,
        val number: PacketNumber = PacketNumber.AsDrawn,
    ) : EndAction

    /** A write-out pass ended with quiche having more to send: held to its pace, or its batch full. */
    data class Held(
        override val at: Duration,
    ) : EndAction

    /** quiche's timeout ran. */
    data class TimerRan(
        override val at: Duration,
    ) : EndAction

    /** The application's write: quiche was offered [offered] bytes of [stream] and took [taken] (its error code when negative). */
    data class StreamWritten(
        override val at: Duration,
        val stream: Long,
        val offered: Int,
        val taken: Int,
        val end: StreamEnd,
    ) : EndAction

    data class CloseAsked(
        override val at: Duration,
        val error: QuicError,
    ) : EndAction

    /** The driver asked for a ping: its keep-alive, or a path that had gone silent. */
    data class Pinged(
        override val at: Duration,
    ) : EndAction

    /** [call] was made, concerning path [path], with its two numbers as [DriverCall] says. */
    data class Called(
        override val at: Duration,
        val call: DriverCall,
        val path: Int,
        val a: Long,
        val b: Long,
    ) : EndAction

    /** quiche took one more connection id of this end's for the peer, told to do as [atLimit] at the peer's limit. */
    data class IdIssued(
        override val at: Duration,
        val atLimit: IdLimit,
    ) : EndAction

    /** This end handed quiche every spare connection id the peer has room for: what an end recorded before ids were recorded did. */
    data class SparesIssued(
        override val at: Duration,
    ) : EndAction
}

/** How long after its write a datagram was to leave. A recording from before edition 3 may hold that moment as the write's own time. */
internal sealed interface PacerHold {
    data object Unrecorded : PacerHold

    data class Of(
        val span: Duration,
    ) : PacerHold
}

/** What quiche was told to do with an id past the peer's limit: refuse it, or retire the oldest (RFC 9000 §5.1.2). */
internal enum class IdLimit { Refuse, PushOut }

/**
 * What the application of a recording made before the core recorded its driver's actions did, which the recording does
 * not hold.
 */
internal sealed interface UnrecordedApp {
    data object Nothing : UnrecordedApp

    /**
     * One write of [bytes] bytes to [stream]. Its conversion puts it right before the first datagram, past the end's last
     * that carries an Initial (its handshake's, however many it sent), that holds a 1-RTT packet and is at least
     * [carriedFrom] bytes long.
     */
    class Wrote(
        val stream: Long,
        val bytes: Int,
        val end: StreamEnd,
        val carriedFrom: Int,
    ) : UnrecordedApp
}

/**
 * Turns the two recordings of one connection, each in the v1 trace grammar (what the core's flight recorder writes, in the
 * order its connection did things), into the [RecordedRun] [replayRecording] puts a fresh quiche pair through. A datagram
 * one end read is found among those the other end's quiche wrote by its bytes; a second arrival of the same bytes is a
 * copy of that datagram. What each end did after it recorded its connection closed is its linger's, not quiche's.
 *
 * A recording holding `PASS` lines holds every action of its driver. One made before it lacks them, and its conversion
 * places them by rule: each run of `DGRAM_OUT` lines with nothing recorded between them
 * (an operation's stages aside, which are written by time, not in order) is one pass, whose end is not known; the application's write stands as
 * [UnrecordedApp] says; an end that recorded closing itself asked quiche to close right before the last datagram it
 * wrote; and a client issued its spare ids right before its first pass to write a 1-RTT packet, a server before its second.
 */
internal object RecordingToRun {
    sealed interface Converted {
        class Run(
            val run: RecordedRun,
        ) : Converted

        /** The [role] recording holds [record], a datagram whose bytes were overwritten before it was written. */
        class PayloadOverwritten(
            val role: QuicRole,
            val record: TraceEvent.DgramOverwritten,
        ) : Converted

        /** The [role] recording lost events before they were written, as its [record] says: what else it holds is not the whole connection. */
        class EventsLost(
            val role: QuicRole,
            val record: TraceEvent.Drop,
        ) : Converted

        /** The [role] recording says with its [record] that from there on it is not the whole connection. */
        class ClaimEnded(
            val role: QuicRole,
            val record: TraceEvent.DriverCall,
        ) : Converted

        /** The [role] recording holds [count] connections, as a sink given to every attempt of one dial does: no line says whose it is. */
        class SeveralConnections(
            val role: QuicRole,
            val count: Int,
        ) : Converted

        /** The [role] recording is a newer recorder's: this reader does not know what its [record] did to the connection. */
        class NotUnderstood(
            val role: QuicRole,
            val record: TraceEvent,
        ) : Converted
    }

    fun convert(
        name: String,
        alpn: String,
        client: List<TraceEvent>,
        server: List<TraceEvent>,
        clientTransport: TransportSetup = TransportSetup(),
        serverTransport: TransportSetup = TransportSetup(),
        clientApp: UnrecordedApp = UnrecordedApp.Nothing,
        serverApp: UnrecordedApp = UnrecordedApp.Nothing,
        opening: PairOpening = PairOpening.Plain,
    ): Converted {
        for ((role, recording) in listOf(QuicRole.Client to client, QuicRole.Server to server)) {
            recording
                .filterIsInstance<TraceEvent.Drop>()
                .firstOrNull { it.type == Losses.OVERFLOW_TYPE || it.type == FLIGHT_RING_TYPE }
                ?.let { return Converted.EventsLost(role, it) }
            val connections = recording.count { it is TraceEvent.DriverCall && it.call == DriverCall.Edition.name && it.a != CLAIM_ENDED }
            if (connections > 1) return Converted.SeveralConnections(role, connections)
            recording.firstOrNull(::isNotUnderstood)?.let { return Converted.NotUnderstood(role, it) }
            recording
                .filterIsInstance<TraceEvent.DriverCall>()
                .firstOrNull { it.call == DriverCall.Edition.name && it.a == CLAIM_ENDED }
                ?.let { return Converted.ClaimEnded(role, it) }
            recording.filterIsInstance<TraceEvent.DgramOverwritten>().firstOrNull()?.let { return Converted.PayloadOverwritten(role, it) }
        }
        val clientLife = lifeOf(client)
        val serverLife = lifeOf(server)
        val clientOut = clientLife.filterIsInstance<TraceEvent.DgramOut>().map { it.payloadHex }
        val serverOut = serverLife.filterIsInstance<TraceEvent.DgramOut>().map { it.payloadHex }
        return Converted.Run(
            RecordedRun(
                name = name,
                alpn = alpn,
                client = endOf(QuicRole.Client, clientTransport, client, clientLife, readsOf(serverOut, serverLife === server), clientApp),
                server = endOf(QuicRole.Server, serverTransport, server, serverLife, readsOf(clientOut, clientLife === client), serverApp),
                opening = openingOf(client, server, opening),
                clientInitial = clientOut.firstOrNull()?.let { ClientInitial.of(bytesOf(it)) } ?: ClientInitial.Unrecorded,
                serverFlight = firstFlightOf(serverLife),
            ),
        )
    }

    private fun firstFlightOf(server: List<TraceEvent>): ServerFlight {
        val answered =
            server
                .withIndex()
                .filter { it.value is TraceEvent.DgramIn }
                .getOrNull(1)
                ?.index ?: server.size
        return ServerFlight.of(server.subList(0, answered).filterIsInstance<TraceEvent.DgramOut>().map { bytesOf(it.payloadHex) })
    }

    private fun isNotUnderstood(event: TraceEvent): Boolean =
        event is TraceEvent.Unrecognized || (event is TraceEvent.DriverCall && DriverCall.entries.none { it.name == event.call })

    /** What the pair of [client] and [server] starts from, or [unrecorded] when they do not say. */
    fun openingOf(
        client: List<TraceEvent>,
        server: List<TraceEvent>,
        unrecorded: PairOpening = PairOpening.Plain,
    ): PairOpening {
        val calls = { events: List<TraceEvent>, call: DriverCall ->
            events.filterIsInstance<TraceEvent.DriverCall>().filter { it.call == call.name }
        }
        val rule = { events: List<TraceEvent>, otherwise: PtoRule ->
            calls(events, DriverCall.FirstRtt).firstOrNull()?.let { if (it.b == 0L) PtoRule.Rfc9002 else PtoRule.Adaptive(it.a, it.b) }
                ?: otherwise
        }
        val session =
            (calls(client, DriverCall.Resumed) + calls(server, DriverCall.Resumed)).firstOrNull()?.let {
                if (it.a == 1L) PairSession.Resumed else PairSession.Fresh
            }
        return PairOpening(
            rule(client, unrecorded.pto),
            rule(server, unrecorded.serverPto),
            session ?: unrecorded.session,
            unrecorded.serverName,
            if (calls(server, DriverCall.FirstRtt).isEmpty()) unrecorded.resetToken else ResetToken.Offered,
        )
    }

    /** What an end did up to its recorded close: after it, what it sent and read was its linger's. */
    private fun lifeOf(recording: List<TraceEvent>): List<TraceEvent> =
        when (val closed = recording.indexOfFirst { it is TraceEvent.State && it.name.endsWith(CLOSED) }) {
            -1 -> recording
            else -> recording.subList(0, closed)
        }

    /**
     * How the end's connection stood: closed by the peer, or by itself when its close went out. Quiche is handed the close where the recording says
     * so ([TraceEvent.CloseAsked]), and the next datagram it writes carries it; what the end reads after that, before its state is recorded, changes
     * nothing any more. An end that recorded closing itself and wrote nothing after it was asked had read the peer's close first: quiche was
     * closed by the peer. A recording from before the asking was recorded tells it by the last datagram alone: written, or read.
     */
    private fun endingOf(
        recording: List<TraceEvent>,
        life: List<TraceEvent>,
    ): RecordedEnding {
        val closed = recording.filterIsInstance<TraceEvent.State>().firstOrNull { it.name.endsWith(CLOSED) } ?: return RecordedEnding.Open
        val detail = closed.detail.orEmpty()
        val asked = life.indexOfFirst { it is TraceEvent.CloseAsked }
        val since = if (asked >= 0) asked else life.indexOfLast { it is TraceEvent.DgramIn }
        val closeWent = life.indexOfLast { it is TraceEvent.DgramOut } > since
        return when {
            detail.startsWith(PEER) -> RecordedEnding.ClosedByPeer
            detail.startsWith(LOCAL) -> if (closeWent) RecordedEnding.ClosedLocally else RecordedEnding.ClosedByPeer
            else -> RecordedEnding.Otherwise(detail)
        }
    }

    private fun endOf(
        role: QuicRole,
        transport: TransportSetup,
        recording: List<TraceEvent>,
        life: List<TraceEvent>,
        reads: Reads,
        unrecorded: UnrecordedApp,
    ): RecordedEnd {
        var ordinal = 0
        val actions = ArrayList<EndAction>()
        val passStarts = ArrayList<Int>()
        var last: TraceEvent? = null
        var leavesOn = 0
        var arrivesOn = 0
        var room = QuichePairByHand.MAX_DATAGRAM
        val recordsCalls = life.any { it is TraceEvent.DriverCall }
        val edition = life.firstNotNullOfOrNull { (it as? TraceEvent.DriverCall)?.takeIf { it.call == DriverCall.Edition.name }?.a } ?: 0L
        val kept = if (edition >= HOLDS_SKIPS) PacketNumber.Kept else PacketNumber.AsDrawn
        val unheld = if (edition >= HOLDS_WRITE_TIMES) PacerHold.Of(Duration.ZERO) else PacerHold.Unrecorded
        var hold = unheld
        var number = kept
        var closing = false
        for (event in life) {
            if (event is TraceEvent.Op) continue
            if (event is TraceEvent.DgramOut && last !is TraceEvent.DgramOut) passStarts += actions.size
            last = event
            when (event) {
                is TraceEvent.DgramIn -> actions += EndAction.Read(event.at, reads.from(event.payloadHex), arrivesOn)
                is TraceEvent.DgramOut ->
                    actions +=
                        EndAction
                            .Wrote(event.at, ordinal++, shapeOf(event.payloadHex), event.len.toIntOrThrow(), leavesOn, room, number, hold)
                            .also {
                                number = kept
                                hold = unheld
                            }
                is TraceEvent.TimerFired -> actions += EndAction.TimerRan(event.at)
                is TraceEvent.StreamWrite ->
                    actions +=
                        EndAction.StreamWritten(event.at, event.streamId, event.offered, event.taken, streamEndOf(event.end))
                is TraceEvent.CloseAsked -> {
                    closing = true
                    actions += EndAction.CloseAsked(event.at, errorOf(event))
                }
                // A close's datagram that had no socket is recorded again as sent, from the socket there is.
                is TraceEvent.Drop -> if (event.type.endsWith(NO_SOCKET) && !closing) actions += EndAction.WroteNowhere(event.at)
                is TraceEvent.DriverCall ->
                    when (val call = DriverCall.valueOf(event.call)) {
                        DriverCall.Edition, DriverCall.FirstRtt, DriverCall.Resumed -> Unit
                        DriverCall.NumberSkipped -> number = PacketNumber.Skipped
                        DriverCall.Departs -> hold = PacerHold.Of(event.a.nanoseconds)
                        DriverCall.LeavesOn -> leavesOn = event.path
                        DriverCall.WriteRoom -> room = event.a.toInt()
                        DriverCall.ArrivedOn -> {
                            arrivesOn = event.path
                            actions[actions.lastIndex] = (actions.last() as EndAction.Read).copy(on = event.path)
                        }
                        else -> actions += EndAction.Called(event.at, call, event.path, event.a, event.b)
                    }
                is TraceEvent.IdIssued -> actions += EndAction.IdIssued(event.at, IdLimit.valueOf(event.atLimit))
                is TraceEvent.PathState -> if (event.phase == PINGED && !recordsCalls) actions += EndAction.Pinged(event.at)
                is TraceEvent.Pass ->
                    if (event.ended == DRAINED) {
                        actions += EndAction.Drained(event.at, number)
                        number = kept
                    } else {
                        actions += EndAction.Held(event.at)
                    }
                else -> Unit
            }
        }
        val recordsItsDriver = life.any { it is TraceEvent.Pass }
        val ending = endingOf(recording, life)
        return RecordedEnd(
            role,
            transport,
            when {
                edition >= HOLDS_DRY_PASSES -> writtenBeforeTheNext(knownToTheEnd(actions))
                recordsItsDriver -> dryPassesToo(writtenBeforeTheNext(knownToTheEnd(actions)))
                else -> placed(role, actions, passStarts, ending, unrecorded)
            },
            ending,
            if (recordsCalls) AppReads.Recorded else AppReads.OnArrival,
            if (edition >= HOLDS_DRY_PASSES) DryPasses.Recorded else DryPasses.PlacedByRule,
        )
    }

    /**
     * [actions] of a recording from before the passes that found quiche dry were recorded, with them placed by rule: each turn of
     * the driver makes one, and quiche does in it what an acknowledgement or a timeout left to do. A turn that read or ran a
     * timeout and wrote nothing had its pass after its last action, unless the pass before it left datagrams the pacer holds:
     * until they are written the driver asks quiche for nothing. Which reads were one turn is judged by their times, so a
     * recording of a busy connection can still be placed wrongly.
     */
    private fun dryPassesToo(actions: List<EndAction>): List<EndAction> {
        val whole = ArrayList<EndAction>(actions.size)
        var owed = Owed.Nothing
        var turnAt = Duration.ZERO
        for (action in actions) {
            val begins =
                when (action) {
                    is EndAction.Read, is EndAction.TimerRan -> action.at > turnAt + ONE_TURNS_READS
                    is EndAction.Wrote -> whole.lastOrNull() is EndAction.Read && action.at > turnAt + LONGEST_TURN
                    else -> false
                }
            if (begins && owed == Owed.Pass) whole += EndAction.Drained(whole.last().at)
            whole += action
            when (action) {
                is EndAction.Read, is EndAction.TimerRan -> {
                    if (owed != Owed.PacedDatagrams) owed = Owed.Pass
                    turnAt = action.at
                }
                is EndAction.Held -> owed = Owed.PacedDatagrams
                is EndAction.Drained -> owed = Owed.Nothing
                is EndAction.Wrote, is EndAction.WroteNowhere, is EndAction.CloseAsked ->
                    if (owed == Owed.Pass) owed = Owed.Nothing
                else -> Unit
            }
        }
        return whole
    }

    /** What a driver's turn still has to do with quiche's output. */
    private enum class Owed { Nothing, Pass, PacedDatagrams }

    /** [actions] where a datagram no file holds is past the other end's file only after the last one that file does hold. */
    private fun knownToTheEnd(actions: List<EndAction>): List<EndAction> {
        val last = actions.indexOfLast { it is EndAction.Read && it.from is Origin.Wrote }
        return actions.mapIndexed { i, action ->
            if (i < last && action is EndAction.Read && action.from == Origin.PastTheFile) action.copy(from = Origin.Unwritten) else action
        }
    }

    /**
     * [actions] with no datagram written later than what the end did next. A datagram quiche's pacer wants on the wire later is
     * recorded at that time, up to milliseconds ahead of the write; quiche's own clock was read at the write, before the next action.
     */
    private fun writtenBeforeTheNext(actions: List<EndAction>): List<EndAction> {
        var next = Duration.INFINITE
        return actions
            .asReversed()
            .map { action ->
                val kept = if (action is EndAction.Wrote && action.at > next) action.copy(at = next) else action
                next = minOf(next, kept.at)
                kept
            }.asReversed()
    }

    /** [actions] of a recording made before the driver's actions were recorded, with them placed by rule. */
    private fun placed(
        role: QuicRole,
        actions: List<EndAction>,
        passStarts: List<Int>,
        ending: RecordedEnding,
        unrecorded: UnrecordedApp,
    ): List<EndAction> {
        fun passOf(wrote: Int): Int = passStarts.last { it <= wrote }
        val inserts = HashMap<Int, MutableList<EndAction>>()

        fun before(
            at: Int,
            action: (Duration) -> EndAction,
        ) {
            inserts.getOrPut(at) { mutableListOf() } += action(actions[at].at)
        }
        val writes = actions.indices.filter { actions[it] is EndAction.Wrote }
        // A client hands quiche its spares in the pass its handshake completes; a server's loop routes them after that pass,
        // and the server hands them over in its next.
        val oneRttPasses = writes.filter { PacketKind.OneRtt in (actions[it] as EndAction.Wrote).shape }.map(::passOf).distinct()
        oneRttPasses.getOrNull(if (role == QuicRole.Client) 0 else 1)?.let { pass -> before(pass) { at -> EndAction.SparesIssued(at) } }
        if (unrecorded is UnrecordedApp.Wrote) {
            val handshake = writes.indexOfLast { PacketKind.Initial in (actions[it] as EndAction.Wrote).shape }
            writes
                .drop(handshake + 1)
                .firstOrNull {
                    val wrote = actions[it] as EndAction.Wrote
                    PacketKind.OneRtt in wrote.shape && wrote.length >= unrecorded.carriedFrom
                }?.let {
                    // Right before the datagram itself: the pass may have written an acknowledgement first.
                    before(it) { at -> EndAction.StreamWritten(at, unrecorded.stream, unrecorded.bytes, unrecorded.bytes, unrecorded.end) }
                }
        }
        // The close went in the last datagram the end wrote before it recorded closing.
        if (ending ==
            RecordedEnding.ClosedLocally
        ) {
            writes.lastOrNull()?.let { before(it) { at -> EndAction.CloseAsked(at, QuicError.NoError) } }
        }
        return actions.flatMapIndexed { i, action -> inserts[i].orEmpty() + action }
    }

    private fun streamEndOf(token: String): StreamEnd = if (token == FINISH) StreamEnd.Finished else StreamEnd.Open

    private fun errorOf(close: TraceEvent.CloseAsked): QuicError =
        when (close.space) {
            APPLICATION -> QuicError.ApplicationError(close.code)
            else -> QuicError.fromTransportCode(close.code)
        }

    /**
     * Finds each datagram an end read among those the other end wrote, oldest first; a second arrival is a copy. One that is
     * not among them is [missing].
     */
    private class Reads(
        private val byBytes: Map<String, ArrayDeque<Int>>,
        private val missing: Origin,
    ) {
        private val last = HashMap<String, Int>()

        fun from(hex: String): Origin {
            val next = byBytes[hex]?.removeFirstOrNull() ?: return last[hex]?.let { Origin.Wrote(it) } ?: missing
            last[hex] = next
            return Origin.Wrote(next)
        }
    }

    /** [stillOpen]: the other end's recording stops without its connection's close, so what is not in it was written after it. */
    private fun readsOf(
        written: List<String>,
        stillOpen: Boolean,
    ) = Reads(
        written.withIndex().groupBy({ it.value }, { it.index }).mapValues { (_, ordinals) -> ArrayDeque(ordinals) },
        if (stillOpen) Origin.PastTheFile else Origin.Unwritten,
    )

    private fun shapeOf(hex: String): List<PacketKind> = packetSpans(bytesOf(hex)).map { it.kind }

    /** Reads and a timeout closer than this may be one turn, whose one pass comes after the last of them. */
    private val ONE_TURNS_READS = 1.milliseconds

    /** A datagram written so long after the last read was written in a later turn: a phone's turns take 3 ms at most. */
    private val LONGEST_TURN = 20.milliseconds

    /** The first [DriverCall.Edition] with the passes that found quiche dry, and the first with the skipped numbers. */
    private const val HOLDS_DRY_PASSES = 1L
    private const val HOLDS_SKIPS = 2L

    /** The first whose datagrams are at the times quiche wrote them. */
    private const val HOLDS_WRITE_TIMES = 3L

    private const val CLOSED = ".Closed"
    private const val LOCAL = "local"
    private const val PEER = "peer"

    /** How a pass that took everything quiche had to send ended: the core's `Wrote.All`. */
    private const val DRAINED = "All"
    private const val PINGED = "Pinged"

    /** The last part of the type a datagram for a path without a socket is dropped with. */
    private const val NO_SOCKET = "NoSocketForPath"

    private const val APPLICATION = "Application"
    private const val FINISH = "Finish"
}

/** The bytes a trace line's hex payload spells. */
internal fun bytesOf(hex: String): ByteArray = ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(HEX).toByte() }

private const val HEX = 16
