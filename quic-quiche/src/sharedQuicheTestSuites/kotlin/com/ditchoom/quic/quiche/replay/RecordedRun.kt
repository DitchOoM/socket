package com.ditchoom.quic.quiche.replay

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.transport.trace.TraceEvent
import kotlin.time.Duration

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
)

/** One end of a [RecordedRun]. */
internal class RecordedEnd(
    val role: QuicRole,
    val transport: TransportSetup,
    /** In the order the end's connection took them, up to its end. */
    val actions: List<EndAction>,
    /** How the end's connection stood when its recording stopped. */
    val end: RecordedEnding,
)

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
}

/** One thing an end's driver did to its quiche connection, at [at] on its own clock. */
internal sealed interface EndAction {
    val at: Duration

    /** quiche read the datagram [from]. */
    data class Read(
        override val at: Duration,
        val from: Origin,
    ) : EndAction

    /** quiche wrote this end's datagram number [ordinal], [length] bytes coalescing [shape]. */
    data class Wrote(
        override val at: Duration,
        val ordinal: Int,
        val shape: List<PacketKind>,
        val length: Int,
    ) : EndAction

    /** A write-out pass ended with quiche having nothing more to send. */
    data class Drained(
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
    ): Converted {
        for ((role, recording) in listOf(QuicRole.Client to client, QuicRole.Server to server)) {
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
                client = endOf(QuicRole.Client, clientTransport, client, clientLife, serverOut, clientApp),
                server = endOf(QuicRole.Server, serverTransport, server, serverLife, clientOut, serverApp),
            ),
        )
    }

    /** What an end did up to its recorded close: after it, what it sent and read was its linger's. */
    private fun lifeOf(recording: List<TraceEvent>): List<TraceEvent> =
        when (val closed = recording.indexOfFirst { it is TraceEvent.State && it.name.endsWith(CLOSED) }) {
            -1 -> recording
            else -> recording.subList(0, closed)
        }

    /**
     * How the end's connection stood: closed by the peer, or by itself when its close went out, in a datagram it wrote
     * after the last it read. An end that recorded closing itself with nothing written since its last read had read the
     * peer's close first: quiche was closed by the peer.
     */
    private fun endingOf(
        recording: List<TraceEvent>,
        life: List<TraceEvent>,
    ): RecordedEnding {
        val closed = recording.filterIsInstance<TraceEvent.State>().firstOrNull { it.name.endsWith(CLOSED) } ?: return RecordedEnding.Open
        val detail = closed.detail.orEmpty()
        val wroteLast = life.indexOfLast { it is TraceEvent.DgramOut } > life.indexOfLast { it is TraceEvent.DgramIn }
        return when {
            detail.startsWith(PEER) -> RecordedEnding.ClosedByPeer
            detail.startsWith(LOCAL) -> if (wroteLast) RecordedEnding.ClosedLocally else RecordedEnding.ClosedByPeer
            else -> RecordedEnding.Otherwise(detail)
        }
    }

    private fun endOf(
        role: QuicRole,
        transport: TransportSetup,
        recording: List<TraceEvent>,
        life: List<TraceEvent>,
        otherOut: List<String>,
        unrecorded: UnrecordedApp,
    ): RecordedEnd {
        val reads = readsOf(otherOut)
        var ordinal = 0
        val actions = ArrayList<EndAction>()
        val passStarts = ArrayList<Int>()
        var last: TraceEvent? = null
        for (event in life) {
            if (event is TraceEvent.Op) continue
            if (event is TraceEvent.DgramOut && last !is TraceEvent.DgramOut) passStarts += actions.size
            last = event
            when (event) {
                is TraceEvent.DgramIn -> actions += EndAction.Read(event.at, reads.from(event.payloadHex))
                is TraceEvent.DgramOut ->
                    actions +=
                        EndAction.Wrote(event.at, ordinal++, shapeOf(event.payloadHex), event.len.toIntOrThrow())
                is TraceEvent.TimerFired -> actions += EndAction.TimerRan(event.at)
                is TraceEvent.StreamWrite ->
                    actions +=
                        EndAction.StreamWritten(event.at, event.streamId, event.offered, event.taken, streamEndOf(event.end))
                is TraceEvent.CloseAsked -> actions += EndAction.CloseAsked(event.at, errorOf(event))
                is TraceEvent.IdIssued -> actions += EndAction.IdIssued(event.at, IdLimit.valueOf(event.atLimit))
                is TraceEvent.Pass -> if (event.ended == DRAINED) actions += EndAction.Drained(event.at)
                else -> Unit
            }
        }
        val recordsItsDriver = life.any { it is TraceEvent.Pass }
        val ending = endingOf(recording, life)
        return RecordedEnd(
            role,
            transport,
            if (recordsItsDriver) actions else placed(role, actions, passStarts, ending, unrecorded),
            ending,
        )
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

    /** Finds each datagram an end read among those the other end wrote, oldest first; a second arrival is a copy. */
    private class Reads(
        private val byBytes: Map<String, ArrayDeque<Int>>,
    ) {
        private val last = HashMap<String, Int>()

        fun from(hex: String): Origin {
            val next = byBytes[hex]?.removeFirstOrNull() ?: return last[hex]?.let { Origin.Wrote(it) } ?: Origin.Unwritten
            last[hex] = next
            return Origin.Wrote(next)
        }
    }

    private fun readsOf(written: List<String>) =
        Reads(written.withIndex().groupBy({ it.value }, { it.index }).mapValues { (_, ordinals) -> ArrayDeque(ordinals) })

    private fun shapeOf(hex: String): List<PacketKind> = packetSpans(bytesOf(hex)).map { it.kind }

    private const val CLOSED = ".Closed"
    private const val LOCAL = "local"
    private const val PEER = "peer"

    /** How a pass that took everything quiche had to send ended: the core's `Wrote.All`. */
    private const val DRAINED = "All"

    private const val APPLICATION = "Application"
    private const val FINISH = "Finish"
}

/** The bytes a trace line's hex payload spells. */
internal fun bytesOf(hex: String): ByteArray = ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(HEX).toByte() }

private const val HEX = 16
