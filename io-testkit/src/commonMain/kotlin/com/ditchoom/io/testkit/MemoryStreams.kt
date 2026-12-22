@file:OptIn(InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.io.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.Arrival
import com.ditchoom.io.BidiStream
import com.ditchoom.io.BidiStreams
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ReplaySafe
import com.ditchoom.io.ResettableSendStream
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.StoppableReceiveStream
import com.ditchoom.io.StreamCode
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.UniStreams
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.RawCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

/** The code space of the in-memory streams: a number on the wire, as QUIC's and HTTP/2's are. */
class MemoryStreamCode(
    val wire: Long,
) : StreamCode {
    override val end: EndCode = RawCode(wire)

    override fun equals(other: Any?): Boolean = other is MemoryStreamCode && other.wire == wire

    override fun hashCode(): Int = wire.hashCode()

    override fun toString(): String = "MemoryStreamCode($wire)"
}

/**
 * One direction of a stream, with the half-close semantics of a QUIC stream and nothing shorter: the writer's
 * [MemorySendStream.closeWrite] is a FIN that arrives after every byte before it; its reset drops what the reader has not
 * read and ends the read at once; the reader's [MemoryReceiveStream.stop] fails the writer's next write. The two directions
 * of a stream are two pipes, so ending one never touches the other. The queue is unbounded: a write never waits.
 * Single-dispatcher use, as the other in-memory fakes.
 */
internal sealed interface Ending {
    data object Open : Ending

    class Ended(
        val end: End,
    ) : Ending
}

internal class MemoryPipe {
    sealed interface Step {
        class Chunk(
            val bytes: ReadBuffer,
        ) : Step

        class Ends(
            val how: End,
        ) : Step
    }

    val steps = Channel<Step>(Channel.UNLIMITED)

    /** Why the writer's writes fail now, once it did end. */
    var writerEnd: Ending = Ending.Open

    /** The end the reader's reads come to the moment they run, bytes unread or not: the writer's reset, or the reader's stop. */
    var cutRead: Ending = Ending.Open

    /** The end the reader came to; every later read answers it again. */
    var readEnd: Ending = Ending.Open
}

/** The sending half of an in-memory stream. */
class MemorySendStream internal constructor(
    private val pipe: MemoryPipe,
) : ResettableSendStream<MemoryStreamCode> {
    override val writePolicy: Deadline = Deadline.UntilClosed

    @InternalIoApi
    override val scopedSends: ScopedSends =
        ScopedSends { bytes, _ ->
            when (val ended = pipe.writerEnd) {
                is Ending.Ended -> Outcome.failed(ended.end)
                Ending.Open -> {
                    val taking = bytes.remaining()
                    val copy = BufferFactory.managed().allocate(taking.bytes)
                    copy.write(bytes)
                    copy.resetForRead()
                    if (taking > 0) pipe.steps.trySend(MemoryPipe.Step.Chunk(copy))
                    Outcome.Ok
                }
            }
        }

    override suspend fun closeWrite(): Outcome<Unit> {
        // What a codec write still owes leaves before our direction ends, as every stream's closeWrite does.
        val owed = scopedSends.flushed(Deadline.UntilClosed)
        if (owed is Failure) return Outcome.failed(owed)
        when (val ended = pipe.writerEnd) {
            is Ending.Ended -> return if (ended.end === End.WeFinished) Outcome.Ok else Outcome.failed(ended.end)
            Ending.Open -> {
                pipe.writerEnd = Ending.Ended(End.WeFinished)
                pipe.steps.trySend(MemoryPipe.Step.Ends(End.PeerFinished))
                return Outcome.Ok
            }
        }
    }

    override fun reset(code: MemoryStreamCode) {
        if (pipe.writerEnd !is Ending.Open) return
        pipe.writerEnd = Ending.Ended(End.WeReset(code.end))
        val seen = End.PeerReset(code.end)
        pipe.cutRead = Ending.Ended(seen)
        pipe.steps.trySend(MemoryPipe.Step.Ends(seen))
    }
}

/** The receiving half of an in-memory stream. */
class MemoryReceiveStream internal constructor(
    private val pipe: MemoryPipe,
) : StoppableReceiveStream<MemoryStreamCode> {
    override val readPolicy: Deadline = Deadline.UntilClosed

    private val source =
        object : ChunkReads {
            override suspend fun next(deadline: Duration): Any {
                val over = pipe.readEnd
                if (over is Ending.Ended) return over.end
                val cutBefore = pipe.cutRead
                if (cutBefore is Ending.Ended) return cutBefore.end.also { pipe.readEnd = cutBefore }
                val step = withTimeoutOrNull(deadline) { pipe.steps.receive() } ?: return DeadlinePassed(0)
                val cutWhileWaiting = pipe.cutRead
                if (cutWhileWaiting is Ending.Ended) return cutWhileWaiting.end.also { pipe.readEnd = cutWhileWaiting }
                return when (step) {
                    is MemoryPipe.Step.Chunk -> step.bytes
                    is MemoryPipe.Step.Ends -> step.how.also { pipe.readEnd = Ending.Ended(it) }
                }
            }
        }

    @InternalIoApi
    override val scopedReads: ScopedReads = ChunkedReads(source)

    override fun stop(code: MemoryStreamCode) {
        if (pipe.readEnd !is Ending.Open || pipe.cutRead !is Ending.Open) return
        val ours = End.WeClosed(code.end)
        pipe.cutRead = Ending.Ended(ours)
        pipe.steps.trySend(MemoryPipe.Step.Ends(ours))
        if (pipe.writerEnd is Ending.Open) pipe.writerEnd = Ending.Ended(End.PeerReset(code.end))
    }
}

/** A bidirectional in-memory stream: what QUIC's is, so both halves reset and stop. */
class MemoryStream internal constructor(
    val send: MemorySendStream,
    val receive: MemoryReceiveStream,
) : BidiStream,
    ResettableSendStream<MemoryStreamCode>,
    StoppableReceiveStream<MemoryStreamCode> {
    override val writePolicy: Deadline get() = send.writePolicy
    override val readPolicy: Deadline get() = receive.readPolicy

    @InternalIoApi
    override val scopedSends: ScopedSends get() = send.scopedSends

    @InternalIoApi
    override val scopedReads: ScopedReads get() = receive.scopedReads

    override suspend fun closeWrite(): Outcome<Unit> = send.closeWrite()

    override fun reset(code: MemoryStreamCode) = send.reset(code)

    override fun stop(code: MemoryStreamCode) = receive.stop(code)
}

/** Two ends of one in-memory bidirectional stream: what one writes the other reads. */
fun memoryStreamPair(): Pair<MemoryStream, MemoryStream> {
    val toRight = MemoryPipe()
    val toLeft = MemoryPipe()
    return MemoryStream(MemorySendStream(toRight), MemoryReceiveStream(toLeft)) to
        MemoryStream(MemorySendStream(toLeft), MemoryReceiveStream(toRight))
}

/**
 * Two ends of one in-memory connection, [local] and [remote], each opening streams the other accepts. A stream opened while
 * the handshake is not complete ([completeHandshake]) arrives [Arrival.Early]; one opened after it arrives
 * [Arrival.Confirmed]. [closedByLocal] ends the connection from [local]: [local] sees [End.WeClosed] and [remote] [End.PeerClosed]
 * (accepting returns that end, later opens fail with it, and a waiting [Arrival.Early.confirmed] fails with it). There is no
 * stream limit, so an open never waits.
 */
class MemoryConnection {
    private val handshake = CompletableDeferred<Outcome<Unit>>()
    private var closed = false
    private var shaken = false

    val local: MemoryStreamHost = MemoryStreamHost(this)
    val remote: MemoryStreamHost = MemoryStreamHost(this)

    init {
        local.peer = remote
        remote.peer = local
    }

    /** The handshake finished: streams opened from now on are confirmed, and every early one can be confirmed. */
    fun completeHandshake() {
        if (!closed && !shaken) {
            shaken = true
            handshake.complete(Outcome.Ok)
        }
    }

    /** [local] closes the connection: it sees [End.WeClosed], [remote] sees [End.PeerClosed]. */
    fun closedByLocal() {
        if (closed) return
        closed = true
        handshake.complete(Outcome.failed(End.WeClosed(EndCode.None)))
        local.inboundBidi.trySend(MemoryStreamHost.Incoming.Over(endFor(local)))
        local.inboundUni.trySend(MemoryStreamHost.Incoming.Over(endFor(local)))
        remote.inboundBidi.trySend(MemoryStreamHost.Incoming.Over(endFor(remote)))
        remote.inboundUni.trySend(MemoryStreamHost.Incoming.Over(endFor(remote)))
    }

    /** What [host] sees of the end: the closer's own close, or the peer's. */
    internal fun endFor(host: MemoryStreamHost): End =
        if (host ===
            local
        ) {
            End.WeClosed(EndCode.None)
        } else {
            End.PeerClosed(EndCode.None, PeerReason.None)
        }

    internal fun ending(): Ending = if (closed) Ending.Ended(End.WeClosed(EndCode.None)) else Ending.Open

    internal fun isShaken(): Boolean = shaken

    internal suspend fun awaitHandshake(): Outcome<Unit> = handshake.await()
}

/** One end of a [MemoryConnection]: opens streams for the other end and accepts what the other end opens. */
class MemoryStreamHost internal constructor(
    private val connection: MemoryConnection,
) : BidiStreams<MemoryStream>,
    UniStreams<MemorySendStream, MemoryReceiveStream> {
    internal sealed interface Incoming<out S> {
        class Arrived<S>(
            val arrival: Arrival<S>,
        ) : Incoming<S>

        class Over(
            val how: End,
        ) : Incoming<Nothing>
    }

    internal lateinit var peer: MemoryStreamHost
    internal val inboundBidi = Channel<Incoming<MemoryStream>>(Channel.UNLIMITED)
    internal val inboundUni = Channel<Incoming<MemoryReceiveStream>>(Channel.UNLIMITED)

    private class Early<S>(
        private val stream: S,
        private val connection: MemoryConnection,
        private val host: MemoryStreamHost,
    ) : Arrival.Early<S>() {
        override suspend fun confirmed(): Outcome<S> =
            connection.awaitHandshake().fold({ Outcome.ok(stream) }, { Outcome.failed(connection.endFor(host)) })

        override fun acceptReplay(safe: ReplaySafe): S = stream
    }

    private fun <S> arrival(stream: S): Arrival<S> =
        if (connection.isShaken()) Arrival.Confirmed(stream) else Early(stream, connection, this)

    override suspend fun open(wait: Deadline): StreamOpen<MemoryStream> {
        val over = connection.ending()
        if (over is Ending.Ended) return StreamOpen.NotOpened.ConnectionEnded(connection.endFor(this))
        val (mine, theirs) = memoryStreamPair()
        peer.inboundBidi.trySend(Incoming.Arrived(peer.arrival(theirs)))
        return StreamOpen.Opened(mine)
    }

    override suspend fun acceptEach(each: suspend (Arrival<MemoryStream>) -> Unit): End = acceptFrom(inboundBidi, each)

    override suspend fun openUni(wait: Deadline): StreamOpen<MemorySendStream> {
        val over = connection.ending()
        if (over is Ending.Ended) return StreamOpen.NotOpened.ConnectionEnded(connection.endFor(this))
        val pipe = MemoryPipe()
        peer.inboundUni.trySend(Incoming.Arrived(peer.arrival(MemoryReceiveStream(pipe))))
        return StreamOpen.Opened(MemorySendStream(pipe))
    }

    override suspend fun acceptUniEach(each: suspend (Arrival<MemoryReceiveStream>) -> Unit): End = acceptFrom(inboundUni, each)

    private suspend fun <S> acceptFrom(
        inbound: Channel<Incoming<S>>,
        each: suspend (Arrival<S>) -> Unit,
    ): End = coroutineScope { drain(inbound, each) }

    private suspend fun <S> CoroutineScope.drain(
        inbound: Channel<Incoming<S>>,
        each: suspend (Arrival<S>) -> Unit,
    ): End {
        while (true) {
            when (val next = inbound.receive()) {
                is Incoming.Arrived -> launch { each(next.arrival) }
                is Incoming.Over -> return next.how
            }
        }
    }
}
