package com.ditchoom.quic.quiche

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.BytesWritten
import com.ditchoom.io.Deadline
import com.ditchoom.io.Resettable
import com.ditchoom.io.WriteResult
import com.ditchoom.io.writeFully
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicStreamClosedException
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicStreamSide
import com.ditchoom.quic.quiche.OwnedHalfCloseable
import com.ditchoom.quic.quiche.OwnedStream
import com.ditchoom.quic.read
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlin.concurrent.Volatile
import kotlin.time.Duration

// Half-close and reset are the transport's cross-platform capability markers
// ([OwnedHalfCloseable] / [Resettable]) — reset is deliberately orthogonal (not a [OwnedStream]) so it
// mixes onto send-only / receive-only streams too. quic defines no duplicates of its own;
// every QUIC/WebTransport stream speaks the one capability vocabulary, so an `is`-smart-cast to a
// capability works uniformly across native and browser backings.

/**
 * A test's view of one QUIC stream as a transport [OwnedStream], wrapping [delegate] under [streamId].
 *
 * [read] or [write] after [close] throws [QuicStreamClosedException]; [write] also throws after [finishWriting].
 * [origin] says whether what arrives can be a 0-RTT replay: reads of a [ByteStreamOrigin.Early] stream wait for the
 * handshake to be confirmed unless [markReplaySafe] is called.
 */
class QuicByteStream(
    val streamId: QuicStreamId,
    private val delegate: OwnedStream,
    val origin: ByteStreamOrigin,
) : OwnedStream,
    OwnedHalfCloseable,
    Resettable {
    /** A stream nothing can replay: opened locally, or by the peer on a confirmed handshake. */
    constructor(streamId: QuicStreamId, delegate: OwnedStream) : this(streamId, delegate, ByteStreamOrigin.Confirmed)

    private val earlyReads: EarlyReads =
        when (origin) {
            ByteStreamOrigin.Confirmed -> EarlyReads.Open
            is ByteStreamOrigin.Early -> EarlyReads.Gated(origin)
        }

    /**
     * Read this stream without waiting for the handshake to be confirmed — **only if processing what it
     * carries twice is harmless**. An attacker who captured the client's first flight can replay a
     * [ByteStreamOrigin.Early] stream's bytes on a connection that will never be confirmed; a read that
     * waits never hands them over, one marked replay-safe does.
     *
     * A no-op on a [ByteStreamOrigin.Confirmed] stream and once the handshake is confirmed; a read already
     * waiting for confirmation proceeds at once.
     */
    fun markReplaySafe() {
        when (val gate = earlyReads) {
            EarlyReads.Open -> Unit
            is EarlyReads.Gated -> gate.open.complete(Unit)
        }
    }

    @Volatile
    private var closed = false

    @Volatile
    private var sendFinished = false

    override val isOpen: Boolean get() = !closed && delegate.isOpen

    override val readPolicy: Deadline get() = delegate.readPolicy

    override val writePolicy: Deadline get() = delegate.writePolicy

    /**
     * Read the next chunk, **transferring the buffer to the caller**: on Outcome bytes the caller
     * owns `buffer` and must release it with `buffer.freeIfNeeded()` once it is done with the bytes.
     *
     * There is no factory under which forgetting that is safe. The QUIC read path always draws
     * from a per-connection pool, so an unreleased buffer is a pool slot that never comes back and
     * every later read allocates fresh; and under the default [com.ditchoom.buffer.BufferFactory.Default]
     * the native allocation behind the buffer is owned by the collector, which schedules itself on
     * managed-heap pressure and therefore does not run for a pointer-sized wrapper in front of 64 KB of
     * native memory. The two compound: a reader that drops every buffer grows address space without
     * bound until a native allocation fails.
     *
     * **Use the scoped [read] (`read(deadline) { … }`, returning [ScopedReadResult]) unless the bytes have to
     * outlive the call** — it releases on every exit path, exception and cancellation included. This
     * overload is for the callers that genuinely keep the buffer, and it is the one the codec/mux path
     * uses: `CodecConnection` hands each chunk to its `StreamProcessor`, which takes ownership.
     *
     * Note the asymmetry with [write], which is zero-copy and takes **no** ownership: the caller still
     * owns the buffer it wrote and still frees it. Read transfers, write does not.
     *
     * ### Terminal results
     * [End.PeerFinished] means the peer sent FIN; [End.PeerReset] means the peer sent RESET_STREAM.
     * Bytes the transport accepted before either are delivered first.
     *
     * ### Early streams
     * The first read of a [ByteStreamOrigin.Early] stream not [marked replay-safe][markReplaySafe] waits
     * for the handshake to be confirmed, then reads under [deadline]. The handshake bounds that wait
     * itself: it ends confirmed, or closed with the reason this throws.
     *
     * @throws QuicCloseException when the connection ends without the peer's FIN or reset for this
     *   stream — an idle timeout, a CONNECTION_CLOSE from either side — after any bytes the transport
     *   already accepted have been delivered. [QuicCloseException.end] says why.
     * @throws QuicStreamClosedException after [close].
     */
    override suspend fun read(deadline: Duration): Outcome<ReadBuffer, Failure> {
        if (closed) throw QuicStreamClosedException(streamId.id, QuicStreamSide.Read)
        when (val gate = earlyReads) {
            EarlyReads.Open -> Unit
            is EarlyReads.Gated -> if (!gate.open.isCompleted) gate.awaitOpen()
        }
        return delegate.read(deadline)
    }

    /**
     * Write [buffer]'s remaining bytes to the stream, zero-copy: the backend reads the buffer in place
     * and takes no ownership — the caller frees it after the call returns (a returned count may be
     * partial; re-enter for the remainder, or use `writeFully`).
     *
     * ### Buffer requirement
     * Where the engine reads [buffer]'s raw address in place, [buffer] must be backed by native memory.
     * Allocate from [QuicConnection.bufferFactory] (or `BufferFactory.deterministic()`); a
     * `BufferFactory.Default` buffer satisfies this on the JVM (direct) but **not** on Linux
     * Kotlin/Native (managed `ByteArray`).
     *
     * @throws QuicNativeMemoryRequiredException if the connection requires native memory and [buffer]
     *   has none — a caller-contract violation, raised before anything is enqueued; the stream is
     *   unaffected and a correctly allocated write can follow.
     * @throws QuicStreamClosedException after [close] or [finishWriting].
     * @throws QuicStreamException if the peer aborted this stream (STOP_SENDING / RESET_STREAM).
     * @throws QuicCloseException if the connection closed.
     */
    override suspend fun writeAvailable(
        buffer: ReadBuffer,
        deadline: Duration,
    ): WriteResult {
        if (closed) throw QuicStreamClosedException(streamId.id, QuicStreamSide.Write)
        if (sendFinished) throw QuicStreamClosedException(streamId.id, QuicStreamSide.Write)
        return delegate.writeAvailable(buffer, deadline)
    }

    override suspend fun writeGathered(
        buffers: List<ReadBuffer>,
        deadline: Duration,
    ): Outcome<BytesWritten, Failure> {
        if (closed) throw QuicStreamClosedException(streamId.id, QuicStreamSide.Write)
        if (sendFinished) throw QuicStreamClosedException(streamId.id, QuicStreamSide.Write)
        return delegate.writeGathered(buffers, deadline)
    }

    /**
     * Write all of [buffer] and finish the send side, with the FIN carried by the last bytes rather than
     * sent after them: a reply that fits one packet leaves in one. Equivalent to `writeFully` followed by
     * [finishWriting] otherwise, and the same zero-copy, no-ownership contract as [write].
     *
     * @throws QuicStreamClosedException after [close] or [finishWriting].
     * @throws QuicStreamException if the peer aborted this stream (STOP_SENDING / RESET_STREAM).
     * @throws QuicCloseException if the connection closed.
     */
    suspend fun writeFullyAndShutdownSend(
        buffer: ReadBuffer,
        deadline: Duration = writePolicy.toDuration(),
    ) {
        if (closed) throw QuicStreamClosedException(streamId.id, QuicStreamSide.Write)
        if (sendFinished) throw QuicStreamClosedException(streamId.id, QuicStreamSide.Write)
        when (val sink = delegate) {
            is FinishingWrite -> {
                sink.writeFullyAndShutdownSend(buffer, deadline)
                sendFinished = true
            }
            else -> {
                delegate.writeFully(buffer, deadline)
                finishWriting()
            }
        }
    }

    override suspend fun finishWriting() {
        if (closed || sendFinished) return
        sendFinished = true
        // Delegate FINs the send side if it can; otherwise this is a best-effort no-op
        // (e.g. a scripted test stream that records writes). Production delegates
        // (QuicheStreamByteStream) implement the half-close.
        (delegate as? OwnedHalfCloseable)?.finishWriting()
    }

    override suspend fun close() {
        if (closed) return // idempotent
        closed = true
        delegate.close()
    }

    override suspend fun reset(errorCode: Long) {
        if (closed) return // idempotent; also a no-op once close()d
        closed = true
        // Production delegates (QuicheStreamByteStream) send RESET_STREAM +
        // STOP_SENDING; a scripted test delegate that isn't resettable just gets a graceful close.
        (delegate as? Resettable)?.reset(errorCode) ?: delegate.close()
    }
}

/** Whether reads of a [QuicByteStream] wait for the handshake its [ByteStreamOrigin.Early] origin awaits. */
private sealed interface EarlyReads {
    /** Nothing to wait for: the stream is [ByteStreamOrigin.Confirmed]. */
    data object Open : EarlyReads

    /** An early stream; [open] completes when the handshake is confirmed or the stream is marked replay-safe. */
    class Gated(
        private val origin: ByteStreamOrigin.Early,
    ) : EarlyReads {
        val open = CompletableDeferred<Unit>()

        /** Suspend until [open]; throws the connection's [QuicCloseException] if the handshake fails first. */
        suspend fun awaitOpen(): Unit =
            coroutineScope {
                val confirmed = async { origin.awaitConfirmation() }
                select {
                    confirmed.onAwait { open.complete(Unit) }
                    open.onAwait { }
                }
                confirmed.cancel()
            }
    }
}

/**
 * A send side that can carry its last bytes and its FIN in one write. [QuicByteStream.writeFullyAndShutdownSend]
 * uses it when the stream it wraps offers it; an engine's stream implements it.
 */
interface FinishingWrite : OwnedHalfCloseable {
    /** Write all of [buffer] and finish the send side with its last bytes. */
    suspend fun writeFullyAndShutdownSend(
        buffer: ReadBuffer,
        deadline: Duration,
    )
}

/**
 * Whether what arrives on a [QuicByteStream] can be a 0-RTT replay. A test harness type only: the library hands a peer's
 * stream over as an `Arrival`, [Confirmed] or `Early`.
 */
sealed interface ByteStreamOrigin {
    /** Nothing can replay it: opened locally, or by the peer on a confirmed handshake. */
    data object Confirmed : ByteStreamOrigin

    /** Arrived in 0-RTT; [confirmation] returns once the handshake is confirmed, and throws if it fails. */
    class Early(
        private val confirmation: suspend () -> Unit,
    ) : ByteStreamOrigin {
        suspend fun awaitConfirmation(): Unit = confirmation()

        override fun toString(): String = "Early"
    }
}
