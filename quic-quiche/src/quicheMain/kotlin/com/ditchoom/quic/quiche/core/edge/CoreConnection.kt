@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.buffer.pool.ChainedWriteBuffer
import com.ditchoom.io.Clocks
import com.ditchoom.io.Deadline
import com.ditchoom.io.chunk.Staging
import com.ditchoom.io.decode.DecodePolicy
import com.ditchoom.io.loop.Published
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.AbortWhy
import com.ditchoom.quic.QuicAbortCodes
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicConnectionIdentity
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicFullHandshakeReason
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicUnreadAtClose
import com.ditchoom.quic.StandbyLink
import com.ditchoom.quic.StandbyLinkChange
import com.ditchoom.quic.StreamPriority
import com.ditchoom.quic.asEnd
import com.ditchoom.quic.quiche.HandshakeRecord
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.Conn
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.HandshakeFate
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.conn.Ledgers
import com.ditchoom.quic.quiche.core.conn.NetworkChange
import com.ditchoom.quic.quiche.core.conn.NetworkWork
import com.ditchoom.quic.quiche.core.conn.OpLog
import com.ditchoom.quic.quiche.core.life.CloseChoice
import com.ditchoom.quic.quiche.core.life.CloseOutcome
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.observe.OpPlace
import com.ditchoom.quic.quiche.core.observe.withDatagramCounts
import com.ditchoom.quic.quiche.core.stream.StreamKind
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.trace.TraceSink
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

/**
 * A connection on the run-to-completion core, and through [public] a public connection.
 * Every call becomes work inside the connection and suspends until the connection has done it; nothing here blocks a
 * thread. A caller on a main dispatcher leaves its work for the loop; any other caller runs it in place when the
 * connection is free.
 */
@Published
internal class CoreConnection(
    internal val conn: Conn,
    internal val edge: EdgeState,
    override val bufferFactory: BufferFactory,
    val remoteAddress: SocketAddress,
    val identity: QuicConnectionIdentity,
    internal val readPolicy: Deadline,
    internal val writePolicy: Deadline,
    scope: CoroutineScope,
    internal val handlers: HandlerSeat,
    /** The codes the library resets a stream with on the application's behalf. */
    internal val codes: QuicAbortCodes,
    /** Whose socket the connection rides: a close waits until a lent one is free again. */
    internal val hold: ChannelHold = ChannelHold.Owned,
    /** Whether its standby link can be changed while it runs. */
    private val standby: StandbyDoor = StandbyDoor.Shut,
    /** What its streams keep unread, and the largest message their `receive` takes by default. */
    maxFrameBytes: ByteCount = DEFAULT_MAX_FRAME_BYTES,
    /** The clocks its streams measure what is left of a read's bound on: its connect's or its server's. */
    override val clocks: Clocks,
    /** The tallies of the endpoint that made it: its client connect's, or its listener's. */
    internal val ledgers: Ledgers,
) : CoroutineScope by scope,
    OutboxHost,
    InboxHost {
    override fun overranSession(): String = identity.session.hex

    override fun overranOnLoop(): String {
        conn.counts.decodeOverran()
        return identity.session.hex
    }

    /**
     * The connection's staging, one memory for every stream's builder writes: made by the first, and ended with the connection. A
     * staging over a plain factory keeps the runs given back to it in a pool of its own, which gives them to the factory when it
     * ends, so a connection that ended without ending it would hold them for good. One made after the end is made ended.
     */
    private sealed interface Builds {
        data object NotMade : Builds

        class Made(
            val staging: Staging,
        ) : Builds

        data object Ended : Builds
    }

    private val builds = AtomicReference<Builds>(Builds.NotMade)

    init {
        edge.closed.invokeOnCompletion { endBuilds() }
    }

    private fun staging(): Staging {
        while (true) {
            when (val now = builds.load()) {
                is Builds.Made -> return now.staging
                is Builds.NotMade -> Builds.Made(Staging(bufferFactory)).let { if (builds.compareAndSet(now, it)) return it.staging }
                is Builds.Ended -> Builds.Made(Staging.ended(bufferFactory)).let { if (builds.compareAndSet(now, it)) return it.staging }
            }
        }
    }

    /** The connection ended: what its staging keeps idle goes back to the factory, and a run still out is freed when it is given back. */
    private fun endBuilds() {
        while (true) {
            when (val now = builds.load()) {
                is Builds.Made -> {
                    now.staging.close()
                    return
                }
                is Builds.NotMade -> if (builds.compareAndSet(now, Builds.Ended)) return
                is Builds.Ended -> return
            }
        }
    }

    override fun chain(): ChainedWriteBuffer = staging().chain()

    override val chunkFactory: BufferFactory
        get() {
            val made = bufferFactory
            return if (made is PurposeFactory) made.chunks else made
        }

    val state: StateFlow<ConnectionPhase> = edge.state
    val unreadAtClose: StateFlow<QuicUnreadAtClose> = edge.unread
    val sessionTicket: StateFlow<QuicSessionTicketState> = edge.ticket

    /** Settled once the handshake completes, or for a server at its accepted 0-RTT, and kept after the connection closes. */
    val resumption: QuicResumptionOutcome
        get() =
            when (val settled = edge.handshake.value) {
                is HandshakeRecord.Settled -> settled.resumption
                HandshakeRecord.Pending -> QuicResumptionOutcome.FullHandshake(QuicFullHandshakeReason.NoTicketOffered)
            }

    /**
     * Where a received frame is decoded: on the loop in the pass that read it, or by the reader, as its size and its codec's
     * cost class say. Fixed for the connection; a test sets another to place frames by other rates.
     */
    override val decodePolicy: DecodePolicy = DecodePolicy.Measured

    /** The rule that takes a decoder back from the loop after a run of overruns: the one every transport's link uses. */
    override val decodePlacement: com.ditchoom.io.decode.DecodeDemotions =
        com.ditchoom.io.decode
            .DecodeDemotions()

    /** The deadlines of this connection's operations that park with a bound, lent from inside. */
    internal val deadlines = OpDeadlines(conn)

    /** The connection's datagrams as the core's own channel, which is the public [com.ditchoom.io.datagram.Datagrams.OnePeer]. */
    internal val coreDatagrams = CoreDatagramChannel(this, conn, edge, bufferFactory, remoteAddress)

    @OptIn(ExperimentalDatagramApi::class)
    fun datagramChannel(): CoreDatagramChannel = coreDatagrams

    /** What the connection counted, any thread: the datagrams it dropped or refused among them. */
    override val counts: ConnCounts get() = conn.counts

    /** How the connection stands: open, or ended and how. */
    override fun end(): EdgeEnd = edge.end()

    /** Any thread, never blocking: asks the network feed for [link]; after the end nothing changes. */
    fun changeStandbyLink(link: StandbyLink): StandbyLinkChange =
        when (end()) {
            is EdgeEnd.Ended -> StandbyLinkChange.Ended
            is EdgeEnd.Open -> standby.change(link)
        }

    /**
     * Suspends until the handshake completes, and returns once it did, whatever ended the connection since: what comes
     * next reports that end. Raises the end of a connection whose handshake never completed, as [connectEnded] names it.
     */
    suspend fun established() {
        state.first { it !is ConnectionPhase.Handshaking }
        when (val end = edge.end()) {
            is EdgeEnd.Open -> Unit
            is EdgeEnd.Ended ->
                when (end.handshake) {
                    is HandshakeFate.Completed -> Unit
                    is HandshakeFate.NotCompleted -> raise(connectEnded(end.end), QuicCloseCircumstance.HandshakeFailed)
                }
        }
    }

    /**
     * As [established], with the end of a connection whose handshake never completed as a value: the success once the handshake
     * completed, whatever ended the connection since.
     */
    suspend fun confirmedOutcome(): Outcome<Unit> {
        state.first { it !is ConnectionPhase.Handshaking }
        return when (val end = edge.end()) {
            is EdgeEnd.Open -> Outcome.Ok
            is EdgeEnd.Ended ->
                when (end.handshake) {
                    is HandshakeFate.Completed -> Outcome.Ok
                    is HandshakeFate.NotCompleted -> Outcome.failed(publicEndOf(end.end).asEnd())
                }
        }
    }

    /** This connection's streams in the core's own shapes: a send half, a receive half, or both. */
    internal val halves = ConnectionHalves(this, edge, readPolicy, maxFrameBytes)

    /** The close point is this call's place in the order of work; once it returns, what no read took is freed. */
    suspend fun close(error: QuicError) {
        closed { CloseWork(error) }
    }

    /** Closes as [choice] says, returning once the connection ended, with how the close went. */
    internal suspend fun close(
        choice: CloseChoice,
        by: CloseAsker = CloseAsker.App,
    ): CloseOutcome = closed { ChosenCloseWork(choice, by) }.outcome

    /** Closes with NO_ERROR as the options' close linger says, returning once the connection ended, with how the close went. */
    internal suspend fun closeAsConfigured(by: CloseAsker): CloseOutcome = closed { ConfiguredCloseWork(by) }.outcome

    /** Closes without waiting; for a caller that has already given up on the connection. */
    fun closeNow(error: QuicError) = conn.submit(CloseWork(error), CallerPlace.HandToLoop)

    /**
     * Closes without waiting, for a connection nobody will read again: what it holds for readers (stream bytes and datagrams
     * no read took) goes back to the pool when it ends. [closeNow] keeps them, for the reads a caller still makes after its own close.
     */
    fun abandon(error: QuicError) {
        edge.giveUp()
        conn.submit(CloseWork(error), CallerPlace.HandToLoop)
    }

    /** Tells the connection the network monitor's news. */
    fun network(change: NetworkChange) = conn.submit(NetworkWork(change), CallerPlace.HandToLoop)

    /** Hands quiche [stream]'s FIN alone, from inside the connection, for a stream closed while a write ending it gave up. */
    internal fun finishAlone(stream: QuicStreamId) = conn.submit(FinWork(stream), CallerPlace.HandToLoop)

    /** Any thread: [work] runs inside, on the loop: a stream's send queue or receiver handing the stream back. */
    override fun handToLoop(work: ConnWork) = conn.submit(work, CallerPlace.HandToLoop)

    override fun armWait(
        wait: Bounded,
        bound: Duration,
        inside: Inside,
    ): Lease = deadlines.arm(wait, bound, inside)

    override fun nowRaw(): Long = conn.nowInside()

    override fun letWaitGo(lease: Lease): Lease = deadlines.disarm(lease)

    override fun letWaitAbandon(lease: Lease): Lease = deadlines.abandon(lease)

    override fun receiverLeft() = handlers.left()

    /** Hands [work] to the connection from a caller at [place]: run in place when the caller may enter. */
    internal fun submit(
        work: ConnWork,
        place: CallerPlace,
    ) = conn.submit(work, place)

    /** [submit], saying where [work] went. */
    internal fun placed(
        work: ConnWork,
        place: CallerPlace,
    ): OpPlace = conn.placed(work, place)

    /** Any thread: the trail of the operations callers hand the connection. */
    val ops: OpLog get() = conn.ops

    /** The caller closed [stream] without reading it to the end: what still arrives is dropped. */
    internal fun abandon(stream: QuicStreamId) {
        edge.letGo(stream)
        conn.submit(AbandonWork(stream), CallerPlace.HandToLoop)
    }

    /**
     * Resets our sending direction of [stream] with [code] once the [queued] bytes its callers queued are acknowledged, or
     * after the connection's write bound; [release] runs then, to free what the stream's queue holds.
     */
    internal fun resetSendingAfterAcked(
        stream: QuicStreamId,
        code: QuicAppErrorCode,
        queued: Long,
        release: Runnable,
    ) = conn.submit(ResetAfterAckWork(stream, code, queued, deadlineOf(writePolicy), release), CallerPlace.HandToLoop)

    /** Resets our sending direction of [stream] with [code]. */
    internal fun resetSending(
        stream: QuicStreamId,
        code: QuicAppErrorCode,
    ) = conn.submit(ResetSendWork(stream, code), CallerPlace.HandToLoop)

    /** Sets how our sending direction of [stream] is scheduled, as [priority] says. */
    internal fun prioritizeSending(
        stream: QuicStreamId,
        priority: StreamPriority,
    ) = conn.submit(PrioritizeWork(stream, priority), CallerPlace.HandToLoop)

    override fun stopReading(
        stream: QuicStreamId,
        code: QuicAppErrorCode,
        why: AbortWhy,
    ) {
        edge.letGo(stream)
        conn.submit(StopWork(stream, code, why), CallerPlace.HandToLoop)
    }

    /** [StreamTable.looked] for [stream] inside the connection: [nothing] runs there when the stream held nothing for its parked read. */
    internal fun lookThenStop(
        stream: QuicStreamId,
        nothing: Runnable,
    ) = conn.submit(LookWork(stream, nothing), CallerPlace.HandToLoop)

    /** Opens the next stream of [kind], waiting at the peer's stream limit for [wait]; the id of the stream it made. */
    internal suspend fun open(
        kind: StreamKind,
        wait: Duration,
    ): QuicStreamId {
        val open = OpenOp(kind, wait, deadlines, conn)
        conn.ops.submitted(open.mark, 0L) { conn.placed(open, placeOf(currentCoroutineContext())) }
        return QuicStreamId(open.answer())
    }

    /** [open] with a refused open as a value. */
    internal suspend fun opened(
        kind: StreamKind,
        wait: Duration,
    ): OpenSettled = opening(kind, wait, currentCoroutineContext()).settled()

    /** An open of a stream of [kind] waiting [wait] at the peer's limit, handed to the connection for a caller in [caller]; the caller takes the answer. */
    internal fun opening(
        kind: StreamKind,
        wait: Duration,
        caller: CoroutineContext,
    ): OpenOp = OpenOp(kind, wait, deadlines, conn).also { conn.ops.submitted(it.mark, 0L) { conn.placed(it, placeOf(caller)) } }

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
    ): Outcome<ReadBuffer> {
        val caller = currentCoroutineContext()
        return resultOf(reading(stream, deadline, streamReads, caller).taken(), caller)
    }

    /** A read handed to the connection for a caller in [caller]; the caller takes the answer. */
    internal fun reading(
        stream: QuicStreamId,
        deadline: Duration,
        streamReads: StreamReads,
        caller: CoroutineContext,
    ): ReadOp =
        streamReads.idleOp(this, stream).arm(deadline, bufferFactory).also {
            conn.ops.submitted(it.mark, stream.id) { conn.placed(it, placeOf(caller)) }
        }

    /** A read op for [stream], run [reuse]. */
    internal fun newReadOp(
        stream: QuicStreamId,
        streamReads: StreamReads,
        reuse: Reuse,
    ): ReadOp = ReadOp(stream, deadlines, conn, edge, streamReads, reuse)

    /** A write op for [stream], run [reuse]. */
    internal fun newWriteOp(
        stream: QuicStreamId,
        reuse: Reuse,
    ): WriteOp = WriteOp(stream, this, reuse)

    /** A write of [buffer] handed to the connection on [op], which the caller owns; the caller takes the answer. */
    internal suspend fun submittedBytes(
        op: WriteOp,
        stream: QuicStreamId,
        buffer: ReadBuffer,
        address: Long,
        end: WriteEnd,
        deadline: Duration,
    ): WriteOp {
        val caller = currentCoroutineContext()
        return op.armBytes(buffer, address, end, deadline, caller).also {
            conn.ops.submitted(it.mark, stream.id) { conn.placed(it, placeOf(caller)) }
        }
    }

    /** A write of our FIN alone handed to the connection on [op], which the caller owns; the caller takes the answer. */
    internal suspend fun submittedFin(
        op: WriteOp,
        stream: QuicStreamId,
        deadline: Duration,
    ): WriteOp {
        val caller = currentCoroutineContext()
        return op.armFin(deadline, caller).also {
            conn.ops.submitted(it.mark, stream.id) { conn.placed(it, placeOf(caller)) }
        }
    }

    /** Lets a client's first flight, held for 0-RTT, leave. */
    fun releaseFirstFlight() = conn.submit(ReleaseFlight(), CallerPlace.HandToLoop)

    /** A caller on a main thread or a loop's never makes system calls; any other may. See [callerPlaceOf]. */
    internal fun placeOf(context: CoroutineContext): CallerPlace = callerPlaceOf(context, mainThreadsOfThisRuntime)
}
