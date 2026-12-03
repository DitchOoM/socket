@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.http3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.ByteStream
import com.ditchoom.buffer.flow.BytesWritten
import com.ditchoom.buffer.flow.HalfCloseable
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.flow.Resettable
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.http3.codec.Http3ErrorCode
import com.ditchoom.socket.http3.codec.Lend
import com.ditchoom.socket.http3.codec.LendAtLeast
import com.ditchoom.socket.http3.codec.LendingSource
import com.ditchoom.socket.http3.codec.PeerResetCode
import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.QuicCloseChoice
import com.ditchoom.socket.quic.QuicConnection
import com.ditchoom.socket.quic.QuicConnectionEnd
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuicIncomingStream
import com.ditchoom.socket.quic.QuicReceiveStream
import com.ditchoom.socket.quic.QuicSendStream
import com.ditchoom.socket.quic.QuicStream
import com.ditchoom.socket.quic.QuicStreamClosedException
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.QuicStreamOrigin
import com.ditchoom.socket.quic.QuicStreamReadException
import com.ditchoom.socket.quic.QuicStreamSide
import com.ditchoom.socket.quic.ReadAtLeast
import com.ditchoom.socket.quic.ScopedRead
import com.ditchoom.socket.quic.StreamOpen
import com.ditchoom.socket.quic.StreamWrite
import com.ditchoom.socket.quic.read
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

// The one place HTTP/3 touches QUIC: QuicLink is the connection, H3Stream a stream. Everything else in this module
// speaks buffer-flow's ByteStream and HTTP/3's own failures, never a QUIC call.

/**
 * HTTP/3's view of one QUIC connection: its streams as [H3Stream]s, the pool every HTTP/3 buffer comes from, and the
 * close HTTP/3 aborts with. The pool takes its memory from the connection's own factory, so a write hands QUIC the
 * memory it reads in place.
 */
internal class QuicLink(
    internal val connection: QuicConnection, // QuicSeamWebTransport.kt, the seam's second file, reaches the datagrams through it
    private val config: TransportConfig,
) {
    /** Every buffer HTTP/3 allocates for this connection; shared by its concurrent readers and writers. */
    val pool: BufferPool = BufferPool(threadingMode = ThreadingMode.MultiThreaded, factory = connection.bufferFactory)

    /** The connection's factory, handed to applications that write request and response bodies. */
    val bufferFactory: BufferFactory get() = connection.bufferFactory

    /** Opens a bidirectional stream, or raises the connection's end or the open's passed deadline. */
    suspend fun openStream(): H3Stream = connection.openStream().fold({ H3Stream.both(it, pool, config) }, { throw notOpened(it) })

    /** Opens a stream this side only sends on, as [openStream] does. */
    suspend fun openUniStream(): H3Stream =
        connection.openSendStream().fold({ H3Stream.sendOnly(it, pool, config) }, { throw notOpened(it) })

    /**
     * Runs [handler] for every stream the peer opens, and returns how the connection ended once it has and every
     * handler has returned. Handlers of one connection interleave at their suspensions; they never run at once.
     */
    suspend fun handleStreams(handler: suspend (H3Stream) -> Unit): QuicConnectionEnd =
        connection.handleStreams { incoming -> handler(H3Stream.incoming(incoming, pool, config)) }

    /** Suspends until the connection has ended, and returns how. */
    suspend fun awaitEnd(): QuicConnectionEnd = connection.awaitEnd()

    /** Closes the connection at once with the HTTP/3 [errorCode] as its application error. */
    suspend fun closeWithError(errorCode: Long) {
        connection.close(QuicCloseChoice.Immediate(QuicError.ApplicationError(errorCode)))
    }

    /** Closes the connection as an HTTP/3 block's [ending] says: gracefully after a return, at once after a throw. */
    suspend fun close(ending: BlockEnding) {
        when (ending) {
            BlockEnding.Returned -> connection.close(QuicCloseChoice.Graceful())
            BlockEnding.Threw -> connection.close(QuicCloseChoice.Immediate())
        }
    }

    private fun notOpened(why: StreamOpen.NotOpened): Http3TransportException =
        Http3TransportException(
            when (why) {
                is StreamOpen.NotOpened.ConnectionEnded -> Http3TransportFailure.ConnectionEnded(why.end)
                StreamOpen.NotOpened.DeadlinePassed -> Http3TransportFailure.OpenDeadlinePassed
            },
        )
}

/** How an HTTP/3 block over a connection ended: what the connection's close is after it. */
internal enum class BlockEnding {
    Returned,
    Threw,
}

/**
 * One QUIC stream as HTTP/3 reads and writes it: a [ByteStream] over the stream's two directions, either of which may
 * be absent. A [lend] is the stream's own bytes, parsed in place by an HTTP/3 frame reader; a [read], for the
 * [ByteStream] readers of instruction streams, copies them into a [copies] buffer the reader owns. A write hands the
 * caller's buffer to QUIC in place. A read or write that does not complete raises [Http3TransportException]; the
 * peer's FIN reads as [ReadResult.End] and its reset as [ReadResult.Reset].
 *
 * Each direction is left once: by its end, a finish, a reset or a stop, whichever comes first. Leaving it again is a
 * no-op, so [close] after [reset], or [reset] after the peer's FIN, tells QUIC nothing twice.
 */
internal class H3Stream private constructor(
    val streamId: QuicStreamId,
    private val sending: Sending,
    private val receiving: Receiving,
    private val copies: BufferFactory,
    override val readPolicy: ReadPolicy,
    override val writePolicy: WritePolicy,
) : ByteStream,
    LendingSource,
    HalfCloseable,
    Resettable {
    private val sendSide = AtomicInt(OPEN)
    private val receiveSide = AtomicInt(OPEN)
    private val handedOver = AtomicInt(OPEN)

    /**
     * Gives the core stream to the WebTransport layer once HTTP/3's reader has given back the bytes after the header it
     * read: the stream keeps them and shows them to the next reader as they were lent, so nothing is copied. HTTP/3 leaves
     * both directions alone from here: [close] and [reset] tell the peer nothing. A second hand-over is refused.
     */
    fun handOver(): StreamHandOver {
        if (!handedOver.compareAndSet(OPEN, LEFT)) return StreamHandOver.AlreadyHandedOver
        sendSide.store(LEFT)
        receiveSide.store(LEFT)
        return StreamHandOver.Handed(rawStream())
    }

    private fun rawStream(): RawStream =
        when (sending) {
            is Sending.To ->
                when (receiving) {
                    is Receiving.From -> RawStream.Both(sending.stream, receiving.stream)
                    Receiving.Absent -> RawStream.SendOnly(sending.stream)
                }
            Sending.Absent ->
                when (receiving) {
                    is Receiving.From -> RawStream.ReceiveOnly(receiving.stream)
                    Receiving.Absent -> error("a stream has a direction") // unreachable: no factory makes one without
                }
        }

    /** Whether what arrives on this stream can be a 0-RTT replay; a stream this side opened cannot. */
    val origin: QuicStreamOrigin
        get() =
            when (receiving) {
                is Receiving.From -> receiving.stream.origin
                Receiving.Absent -> QuicStreamOrigin.Confirmed
            }

    /** Lets reads of an early stream run before the handshake is confirmed. */
    fun markReplaySafe() {
        when (receiving) {
            is Receiving.From -> receiving.stream.markReplaySafe()
            Receiving.Absent -> Unit
        }
    }

    override val isOpen: Boolean get() = sendSide.load() == OPEN || receiveSide.load() == OPEN

    override suspend fun read(deadline: Duration): ReadResult =
        when (receiving) {
            is Receiving.From -> readFrom(receiving.stream, deadline)
            Receiving.Absent -> ReadResult.End
        }

    private suspend fun readFrom(
        receive: QuicReceiveStream,
        deadline: Duration,
    ): ReadResult =
        try {
            receive.read(readPolicyFor(deadline)) { lent -> copyOf(lent) }.fold(
                { ReadResult.Data(it) },
                { why -> noData(why, deadline) },
            )
        } catch (stopped: QuicStreamClosedException) {
            throw Http3TransportException(Http3TransportFailure.ReadingStopped(streamId.toHttp3StreamId()))
        } catch (refused: QuicStreamReadException) {
            throw Http3TransportException(Http3TransportFailure.ReadRefused(streamId.toHttp3StreamId(), refused.error))
        }

    override suspend fun lend(
        atLeast: LendAtLeast,
        timeout: Duration,
    ): Lend =
        when (receiving) {
            is Receiving.From -> lendFrom(receiving.stream, atLeast, timeout)
            Receiving.Absent -> Lend.Finished
        }

    private suspend fun lendFrom(
        receive: QuicReceiveStream,
        atLeast: LendAtLeast,
        deadline: Duration,
    ): Lend =
        try {
            // The core answers the lent bytes, or why there are none.
            when (val got = receive.readNextKeeping(readPolicyFor(deadline), ReadAtLeast.of(atLeast.bytes))) {
                is ReadBuffer -> Lend.Lent(got)
                else -> notLent(got as ScopedRead.NoData, deadline)
            }
        } catch (stopped: QuicStreamClosedException) {
            throw Http3TransportException(Http3TransportFailure.ReadingStopped(streamId.toHttp3StreamId()))
        } catch (refused: QuicStreamReadException) {
            throw Http3TransportException(Http3TransportFailure.ReadRefused(streamId.toHttp3StreamId(), refused.error))
        }

    private fun notLent(
        why: ScopedRead.NoData,
        deadline: Duration,
    ): Lend =
        when (why) {
            ScopedRead.End.PeerFinished -> {
                receiveSide.store(LEFT)
                Lend.Finished
            }
            is ScopedRead.End.PeerReset -> {
                receiveSide.store(LEFT)
                Lend.Reset(PeerResetCode.Carried(why.code.value))
            }
            // A plain read never answers Broken (only a typed frame read does); were it to, the stream gives no more.
            is ScopedRead.Broken -> {
                receiveSide.store(LEFT)
                Lend.Reset(PeerResetCode.Uncarried)
            }
            is ScopedRead.End.ConnectionEnded ->
                Lend.ConnectionGone(Http3TransportException(Http3TransportFailure.ConnectionEnded(why.end)))
            ScopedRead.DeadlinePassed ->
                throw Http3TransportException(Http3TransportFailure.ReadDeadlinePassed(streamId.toHttp3StreamId(), deadline))
        }

    /** Reads and drops the stream's bytes, none copied, until the peer finishes or resets it. */
    suspend fun discardToEnd(deadline: Duration) {
        while (true) {
            when (val lent = lend(LendAtLeast.Any, deadline)) {
                is Lend.Lent -> {
                    lent.bytes.position(lent.bytes.limit())
                    giveBack(lent.bytes)
                }
                Lend.Finished, is Lend.Reset -> return
                is Lend.ConnectionGone -> throw lent.failure
            }
        }
    }

    override fun giveBack(bytes: ReadBuffer) {
        when (receiving) {
            is Receiving.From -> receiving.stream.readKept(bytes)
            Receiving.Absent -> Unit
        }
    }

    override fun allocate(size: Int): PlatformBuffer = copies.allocate(size)

    /** The stream outlives its frame readers; leaving it is [close]'s. */
    override fun letGo() = Unit

    private fun copyOf(lent: ReadBuffer): ReadBuffer {
        val copy = copies.allocate(lent.remaining().coerceAtLeast(1))
        copy.write(lent)
        copy.resetForRead()
        return copy
    }

    private fun noData(
        why: ScopedRead.NoData,
        deadline: Duration,
    ): ReadResult =
        when (why) {
            ScopedRead.End.PeerFinished -> {
                receiveSide.store(LEFT)
                ReadResult.End
            }
            // A plain read never answers Broken (only a typed frame read does); were it to, the stream gives no more.
            is ScopedRead.End.PeerReset, is ScopedRead.Broken -> {
                receiveSide.store(LEFT)
                ReadResult.Reset
            }
            is ScopedRead.End.ConnectionEnded -> throw Http3TransportException(Http3TransportFailure.ConnectionEnded(why.end))
            ScopedRead.DeadlinePassed ->
                throw Http3TransportException(Http3TransportFailure.ReadDeadlinePassed(streamId.toHttp3StreamId(), deadline))
        }

    override suspend fun write(
        buffer: ReadBuffer,
        deadline: Duration,
    ): BytesWritten {
        val bytes = buffer.remaining()
        written(sender().write(buffer, policy = writePolicyFor(deadline)))
        return BytesWritten(bytes)
    }

    /** Writes every byte of [buffer] with this direction's FIN on the last of them, and leaves the direction. */
    suspend fun writeFullyAndShutdownSend(
        buffer: ReadBuffer,
        deadline: Duration = writePolicy.toDeadline(),
    ) {
        val send = sender()
        sendSide.store(LEFT)
        written(send.writeAndFinish(buffer, writePolicyFor(deadline)))
    }

    /** Finishes this direction: the peer reads everything written, then the end. A finish the peer refused is moot. */
    override suspend fun shutdownSend() {
        when (sending) {
            is Sending.To -> if (sendSide.compareAndSet(OPEN, LEFT)) finished(sending.stream.finish())
            Sending.Absent -> Unit
        }
    }

    // A FIN another sender's write refused is not sent: the direction stays open and the refusal is loud, never dropped.
    private fun finished(outcome: StreamWrite) {
        when (outcome) {
            StreamWrite.NotWritten.SenderBusy -> {
                sendSide.store(OPEN)
                throw Http3TransportException(Http3TransportFailure.SenderBusy(streamId.toHttp3StreamId()))
            }
            StreamWrite.Written, StreamWrite.NotWritten.Finished, is StreamWrite.NotWritten.PeerStopped,
            is StreamWrite.NotWritten.ConnectionEnded, is StreamWrite.NotWritten.DeadlinePassed, is StreamWrite.NotWritten.TooLarge,
            -> Unit
        }
    }

    /** Finishes the sending direction and stops a receiving one not read to its end with `H3_NO_ERROR`. */
    override suspend fun close() {
        shutdownSend()
        stopReading(Http3ErrorCode.NO_ERROR)
    }

    /** Resets the sending direction and stops the receiving one, each with [errorCode], when not already left. */
    override suspend fun reset(errorCode: Long) {
        val code = QuicAppErrorCode(errorCode)
        when (sending) {
            is Sending.To -> if (sendSide.compareAndSet(OPEN, LEFT)) sending.stream.reset(code)
            Sending.Absent -> Unit
        }
        stopReading(errorCode)
    }

    private fun stopReading(errorCode: Long) {
        when (receiving) {
            is Receiving.From -> if (receiveSide.compareAndSet(OPEN, LEFT)) receiving.stream.stop(QuicAppErrorCode(errorCode))
            Receiving.Absent -> Unit
        }
    }

    private fun sender(): QuicSendStream =
        when (sending) {
            is Sending.To -> sending.stream
            Sending.Absent -> throw UnsupportedOperationException("stream ${streamId.id} has no sending direction")
        }

    private fun written(outcome: StreamWrite) {
        when (outcome) {
            StreamWrite.Written -> Unit
            // The seam's contract throws for a write after this side ended the direction, as the 4.x seam did.
            StreamWrite.NotWritten.Finished -> throw QuicStreamClosedException(streamId.id, QuicStreamSide.Write)
            // Two writes at once on one stream are this module's own bug: thrown as the read side's ReadRefused is.
            StreamWrite.NotWritten.SenderBusy ->
                throw Http3TransportException(Http3TransportFailure.SenderBusy(streamId.toHttp3StreamId()))
            is StreamWrite.NotWritten.TooLarge ->
                throw Http3TransportException(
                    Http3TransportFailure.TooLarge(streamId.toHttp3StreamId(), outcome.neededBytes, outcome.maxBytes),
                )
            is StreamWrite.NotWritten.PeerStopped ->
                throw Http3TransportException(Http3TransportFailure.PeerStopped(streamId.toHttp3StreamId(), outcome.code))
            is StreamWrite.NotWritten.ConnectionEnded ->
                throw Http3TransportException(Http3TransportFailure.ConnectionEnded(outcome.end))
            is StreamWrite.NotWritten.DeadlinePassed ->
                throw Http3TransportException(
                    Http3TransportFailure.WriteDeadlinePassed(streamId.toHttp3StreamId(), outcome.bytesTaken),
                )
        }
    }

    // The policies a read or write names most: the configured one, handed back as it is, so no call allocates one.
    private fun readPolicyFor(deadline: Duration): ReadPolicy =
        when {
            deadline == readPolicy.toDeadline() -> readPolicy
            deadline.isInfinite() -> ReadPolicy.UntilClosed
            else -> ReadPolicy.Bounded(deadline)
        }

    private fun writePolicyFor(deadline: Duration): WritePolicy =
        when {
            deadline == writePolicy.toDeadline() -> writePolicy
            deadline.isInfinite() -> WritePolicy.UntilClosed
            else -> WritePolicy.Bounded(deadline)
        }

    private sealed interface Sending {
        class To(
            val stream: QuicSendStream,
        ) : Sending

        data object Absent : Sending
    }

    private sealed interface Receiving {
        class From(
            val stream: QuicReceiveStream,
        ) : Receiving

        data object Absent : Receiving
    }

    companion object {
        private const val OPEN = 0
        private const val LEFT = 1

        fun both(
            stream: QuicStream,
            copies: BufferFactory,
            config: TransportConfig,
        ): H3Stream =
            H3Stream(stream.id, Sending.To(stream.send), Receiving.From(stream.receive), copies, config.readPolicy, config.writePolicy)

        fun sendOnly(
            stream: QuicSendStream,
            copies: BufferFactory,
            config: TransportConfig,
        ): H3Stream = H3Stream(stream.id, Sending.To(stream), Receiving.Absent, copies, config.readPolicy, config.writePolicy)

        fun incoming(
            stream: QuicIncomingStream,
            copies: BufferFactory,
            config: TransportConfig,
        ): H3Stream =
            when (stream) {
                is QuicStream -> both(stream, copies, config)
                is QuicReceiveStream ->
                    H3Stream(stream.id, Sending.Absent, Receiving.From(stream), copies, config.readPolicy, config.writePolicy)
            }
    }
}
