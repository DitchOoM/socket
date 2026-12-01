package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.flow.ConnectedDatagramChannel
import com.ditchoom.buffer.flow.ExperimentalDatagramApi
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.flow.SocketAddress
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.socket.quic.HandshakeRecord
import com.ditchoom.socket.quic.QuicAbortCodes
import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.QuicCloseCircumstance
import com.ditchoom.socket.quic.QuicConnectionIdentity
import com.ditchoom.socket.quic.QuicConnectionState
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuicFullHandshakeReason
import com.ditchoom.socket.quic.QuicPathState
import com.ditchoom.socket.quic.QuicResumptionOutcome
import com.ditchoom.socket.quic.QuicSessionTicketState
import com.ditchoom.socket.quic.QuicStatsRead
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.QuicUnreadAtClose
import com.ditchoom.socket.quic.ServerCertificateRefusal
import com.ditchoom.socket.quic.StandbyLink
import com.ditchoom.socket.quic.StandbyLinkChange
import com.ditchoom.socket.quic.core.conn.CallerPlace
import com.ditchoom.socket.quic.core.conn.Conn
import com.ditchoom.socket.quic.core.conn.ConnWork
import com.ditchoom.socket.quic.core.conn.HandshakeFate
import com.ditchoom.socket.quic.core.conn.NetworkChange
import com.ditchoom.socket.quic.core.conn.NetworkWork
import com.ditchoom.socket.quic.core.life.CloseChoice
import com.ditchoom.socket.quic.core.life.CloseOutcome
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.observe.ConnCounts
import com.ditchoom.socket.quic.core.observe.withDatagramCounts
import com.ditchoom.socket.quic.core.stream.StreamKind
import com.ditchoom.socket.testkit.trace.TraceSink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

/**
 * A connection on the run-to-completion core, and through [public] a public connection.
 * Every call becomes work inside the connection and suspends until the connection has done it; nothing here blocks a
 * thread. A caller on a main dispatcher leaves its work for the loop; any other caller runs it in place when the
 * connection is free.
 */
internal class CoreConnection(
    private val conn: Conn,
    internal val edge: EdgeState,
    val bufferFactory: BufferFactory,
    val remoteAddress: SocketAddress,
    val identity: QuicConnectionIdentity,
    internal val readPolicy: ReadPolicy,
    internal val writePolicy: WritePolicy,
    /** How long an open waits at the peer's stream limit. */
    private val openBound: Duration,
    scope: CoroutineScope,
    internal val handlers: HandlerSeat,
    /** The codes the library resets a stream with on the application's behalf. */
    internal val codes: QuicAbortCodes,
    /** Whose socket the connection rides: a close waits until a lent one is free again. */
    internal val hold: ChannelHold = ChannelHold.Owned,
    /** Whether its standby link can be changed while it runs. */
    private val standby: StandbyDoor = StandbyDoor.Shut,
) : CoroutineScope by scope {
    val state: StateFlow<QuicConnectionState> = edge.state
    val unreadAtClose: StateFlow<QuicUnreadAtClose> = edge.unread
    val pathState: StateFlow<QuicPathState> = MutableStateFlow(QuicPathState.Original)
    val sessionTicket: StateFlow<QuicSessionTicketState> = edge.ticket

    /** Settled once the handshake completes, or for a server at its accepted 0-RTT, and kept after the connection closes. */
    val resumption: QuicResumptionOutcome
        get() =
            when (val settled = edge.handshake.value) {
                is HandshakeRecord.Settled -> settled.resumption
                HandshakeRecord.Pending -> QuicResumptionOutcome.FullHandshake(QuicFullHandshakeReason.NoTicketOffered)
            }

    /** The deadlines of this connection's operations that park with a bound, lent from inside. */
    internal val deadlines = OpDeadlines(conn)

    /** The connection's datagrams as the core's own channel, whose send answers a [com.ditchoom.socket.quic.DatagramSend]. */
    internal val coreDatagrams = CoreDatagramChannel(this, conn, edge, bufferFactory, remoteAddress)

    @OptIn(ExperimentalDatagramApi::class)
    fun datagramChannel(): ConnectedDatagramChannel = coreDatagrams

    /** What the connection counted, any thread: the datagrams it dropped or refused among them. */
    internal val counts: ConnCounts get() = conn.counts

    /** How the connection stands: open, or ended and how. */
    fun end(): EdgeEnd = edge.end()

    /** Any thread, never blocking: asks the network feed for [link]; after the end nothing changes. */
    fun changeStandbyLink(link: StandbyLink): StandbyLinkChange =
        when (end()) {
            is EdgeEnd.Ended -> StandbyLinkChange.Ended
            is EdgeEnd.Open -> standby.change(link)
        }

    /**
     * Suspends until the handshake completes, and returns once it did, whatever ended the connection since: what comes
     * next reports that end. Raises the end of a connection whose handshake never completed.
     */
    suspend fun established() {
        state.first { it is QuicConnectionState.Established || it is QuicConnectionState.Closed }
        when (val end = edge.end()) {
            is EdgeEnd.Open -> Unit
            is EdgeEnd.Ended ->
                when (end.handshake) {
                    is HandshakeFate.Completed -> Unit
                    is HandshakeFate.NotCompleted -> raise(Raised.ConnEnded(end.end), QuicCloseCircumstance.HandshakeFailed)
                }
        }
    }

    /** Ends a client whose check of its server outlasted the handshake's deadline, as a handshake past it, and raises that end. */
    suspend fun endOverdue(): Nothing = endedBy(ServerCheckOverdue())

    /**
     * Ends a client whose check refused its server, for [refusal], and raises the refusal once the connection has ended:
     * the check's verdict, even where the server's own close ended the connection first.
     */
    suspend fun endRefused(refusal: ServerCertificateRefusal): Nothing {
        conn.submit(ServerCheckRefused(refusal), CallerPlace.HandToLoop)
        edge.closed.await()
        raise(Raised.ConnEnded(ConnEnd.ServerCertificateRefused(refusal)), QuicCloseCircumstance.HandshakeFailed)
    }

    /** Hands [ending] to the connection and raises the end the connection then has, whichever it is. */
    private suspend fun endedBy(ending: ConnWork): Nothing {
        conn.submit(ending, CallerPlace.HandToLoop)
        raise(Raised.ConnEnded(edge.closed.await().end), QuicCloseCircumstance.HandshakeFailed)
    }

    /** This connection's streams in the core's own shapes: a send half, a receive half, or both. */
    internal val halves = StreamHalves(this, edge, readPolicy, writePolicy)

    /** Opens the next bidirectional stream as one carrying values of [T] framed by [codec]. */
    internal suspend fun <T : Any> openTypedStream(
        codec: Codec<T>,
        config: TypedStreamConfig = TypedStreamConfig(malformedFrameCode = codes.brokenFrame),
    ): TypedQuicStream<T> = typed(open(StreamKind.Bidirectional), codec, config)

    /** Accepts the next stream the peer opened as one carrying values of [T] framed by [codec]. */
    internal suspend fun <T : Any> acceptTypedStream(
        codec: Codec<T>,
        config: TypedStreamConfig = TypedStreamConfig(malformedFrameCode = codes.brokenFrame),
    ): TypedQuicStream<T> =
        typed(
            QuicStreamId(
                edge.incoming.bidirectional
                    .receive()
                    .id,
            ),
            codec,
            config,
        )

    private fun <T : Any> typed(
        id: QuicStreamId,
        codec: Codec<T>,
        config: TypedStreamConfig,
    ): TypedQuicStream<T> = TypedQuicStream(this, conn, id, codec, config, readPolicy, writePolicy, bufferFactory)

    /** The close point is this call's place in the order of work; once it returns, what no read took is freed. */
    suspend fun close(error: QuicError) {
        if (!edge.closed.isCompleted) conn.submit(CloseWork(error), CallerPlace.HandToLoop)
        edge.closedByCaller()
    }

    /** Closes as [choice] says, returning once the connection ended, with how the close went. */
    internal suspend fun close(choice: CloseChoice): CloseOutcome {
        if (!edge.closed.isCompleted) conn.submit(ChosenCloseWork(choice), CallerPlace.HandToLoop)
        return edge.closedByCaller().outcome
    }

    /** Closes without waiting; for a caller that has already given up on the connection. */
    fun closeNow(error: QuicError) = conn.submit(CloseWork(error), CallerPlace.HandToLoop)

    /** Tells the connection the network monitor's news. */
    fun network(change: NetworkChange) = conn.submit(NetworkWork(change), CallerPlace.HandToLoop)

    /** Hands quiche [stream]'s FIN alone, from inside the connection, for a stream closed while a write ending it gave up. */
    internal fun finishAlone(stream: QuicStreamId) = conn.submit(FinWork(stream), CallerPlace.HandToLoop)

    /** Any thread: [work] runs inside, on the loop: a stream's send queue or receiver handing the stream back. */
    internal fun handToLoop(work: ConnWork) = conn.submit(work, CallerPlace.HandToLoop)

    /** Hands [work] to the connection from a caller at [place]: run in place when the caller may enter. */
    internal fun submit(
        work: ConnWork,
        place: CallerPlace,
    ) = conn.submit(work, place)

    /** The caller closed [stream] without reading it to the end: what still arrives is dropped. */
    internal fun abandon(stream: QuicStreamId) {
        edge.letGo(stream)
        conn.submit(AbandonWork(stream), CallerPlace.HandToLoop)
    }

    /** Resets our sending direction of [stream] with [code]. */
    internal fun resetSending(
        stream: QuicStreamId,
        code: QuicAppErrorCode,
    ) = conn.submit(ResetSendWork(stream, code), CallerPlace.HandToLoop)

    /** Tells the peer to stop sending on [stream] with [code]; what still arrives is dropped. */
    internal fun stopReading(
        stream: QuicStreamId,
        code: QuicAppErrorCode,
    ) {
        edge.letGo(stream)
        conn.submit(StopWork(stream, code), CallerPlace.HandToLoop)
    }

    /** Opens the next stream of [kind] under the connection's open policy; the id of the stream it made. */
    internal suspend fun open(kind: StreamKind): QuicStreamId {
        val open = OpenOp(kind, openBound, deadlines, conn)
        conn.submit(open, placeOf(currentCoroutineContext()))
        return QuicStreamId(open.answer())
    }

    /** [open] with a refused open as a value. */
    internal suspend fun opened(kind: StreamKind): OpenSettled = opening(kind, currentCoroutineContext()).settled()

    /** An open of a stream of [kind] handed to the connection for a caller in [caller]; the caller takes the answer. */
    internal fun opening(
        kind: StreamKind,
        caller: CoroutineContext,
    ): OpenOp = OpenOp(kind, openBound, deadlines, conn).also { conn.submit(it, placeOf(caller)) }

    /** Read inside the connection when asked; nothing is counted for it otherwise. */
    suspend fun stats(): QuicStatsRead =
        suspendCancellableCoroutine { cont -> conn.submit(StatsWork(cont), CallerPlace.HandToLoop) }
            .withDatagramCounts(conn.counts)
            .withSocketDrops(hold)

    /** What the connection waits on: its published life and counts, and what the thread inside saw, if one answers within [bound]. */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun stallReport(bound: Duration): StallReport {
        val answer = CompletableDeferred<InsideAnswer>()
        conn.submit(StallWork(answer), CallerPlace.HandToLoop)
        val inside =
            select {
                answer.onAwait { it }
                onTimeout(bound) { InsideAnswer.NoAnswer(bound) }
            }
        return StallReport(conn.life(), conn.counts.seen(), inside)
    }

    /** Writes the connection's flight recording, in the trace grammar, into [sink]. */
    suspend fun dumpFlight(sink: TraceSink): FlightDump =
        suspendCancellableCoroutine { cont -> conn.submit(DumpWork(sink, cont), CallerPlace.HandToLoop) }

    internal suspend fun read(
        stream: QuicStreamId,
        deadline: Duration,
        streamReads: StreamReads,
    ): ReadResult {
        val op = ReadOp(stream, deadline, deadlines, conn, edge, bufferFactory, streamReads)
        conn.submit(op, placeOf(currentCoroutineContext()))
        return op.answer()
    }

    /** A read handed to the connection for a caller in [caller]; the caller takes the answer. */
    internal fun reading(
        stream: QuicStreamId,
        deadline: Duration,
        streamReads: StreamReads,
        caller: CoroutineContext,
    ): ReadOp = ReadOp(stream, deadline, deadlines, conn, edge, bufferFactory, streamReads).also { conn.submit(it, placeOf(caller)) }

    /** A write handed to the connection; its caller takes the answer. */
    internal suspend fun submitted(
        stream: QuicStreamId,
        source: WriteSource,
        deadline: Duration,
    ): WriteOp {
        val caller = currentCoroutineContext()
        return WriteOp(stream, source, deadline, deadlines, conn, caller).also { conn.submit(it, placeOf(caller)) }
    }

    /** Lets a client's first flight, held for 0-RTT, leave. */
    fun releaseFirstFlight() = conn.submit(ReleaseFlight(), CallerPlace.HandToLoop)

    /** A caller on a main thread never makes system calls; any other may. See [callerPlaceOf]. */
    internal fun placeOf(context: CoroutineContext): CallerPlace = callerPlaceOf(context, mainThreadsOfThisRuntime)
}
