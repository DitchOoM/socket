package com.ditchoom.quic

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.io.ByteIn
import com.ditchoom.io.ByteOut
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.IoDsl
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.ScopedSends
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Value
import com.ditchoom.transport.InternalSocketApi
import kotlin.jvm.JvmInline

/**
 * A stream the peer opened, as [QuicConnection.handleStreams] hands it over: a [QuicStream] with both directions, or a
 * [QuicReceiveStream] the peer only sends on.
 */
@IoDsl
sealed interface QuicIncomingStream {
    val id: QuicStreamId
}

/**
 * The sending direction of a stream. [send] on it as on every [ByteOut], from any number of coroutines; the overloads that
 * take a [SendEnd] can finish it in the same packet as its last bytes. Nothing blocks a thread, and all of it is safe from
 * a main thread.
 *
 * A send's failure ends this direction, and every later call answers the same: [com.ditchoom.outcome.End.PeerReset] when the
 * peer asked to stop (STOP_SENDING) with its [QuicAppErrorCode], how the connection ended, or
 * [com.ditchoom.outcome.DeadlinePassed], after which the direction is reset so that the peer never reads a part as the
 * whole. So a sender may send without looking and read [finish]'s answer. [com.ditchoom.outcome.TooLarge] and
 * [com.ditchoom.outcome.Busy] took nothing and end nothing. After our own [finish] or [reset], a send answers
 * [com.ditchoom.outcome.End.WeFinished] or [com.ditchoom.outcome.End.WeReset].
 */
@IoDsl
@OptIn(InternalSocketApi::class)
@SubclassOptInRequired(InternalSocketApi::class)
interface QuicSendStream : ByteOut {
    val id: QuicStreamId

    @InternalSocketApi
    override val scopedSends: QuicSends

    /**
     * Encodes [value] with [encoder] on the caller's thread and queues all of it, or nothing, and returns at once; safe from
     * any thread, a [QuicStreamReceiver]'s included. With [SendEnd.Finish] our FIN follows its bytes.
     *
     * [com.ditchoom.outcome.Busy] when the queue has no room now ([BusyKind.FlowWindow][com.ditchoom.outcome.BusyKind.FlowWindow]:
     * [awaitRoom], then try again) or another send is under way ([BusyKind.Sender][com.ditchoom.outcome.BusyKind.Sender]), and
     * [com.ditchoom.outcome.TooLarge] for a value the queue never takes in one piece. What [encoder] throws is thrown
     * unchanged, with nothing queued.
     */
    fun <T> trySend(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd = SendEnd.More,
    ): Outcome<Unit>

    /** Waits until the send queue has room, as [policy] allows; a passed deadline leaves the direction open. */
    suspend fun awaitRoom(policy: Deadline = Deadline.UntilClosed): Outcome<Unit>

    /**
     * Ends this direction after the sends made before it: the peer reads everything sent, then the end. Its failure is the one
     * that ended this direction. Finishing twice answers the same.
     */
    suspend fun finish(): Outcome<Unit>

    /** Abandons this direction with [code] (RESET_STREAM): the peer may never read what was sent. Once only. */
    fun reset(code: QuicAppErrorCode)

    /** Queues our FIN after the bytes queued before it, and returns at once, as [trySend] does. */
    fun tryFinish(): Outcome<Unit>

    /**
     * Our FIN is owed after the bytes sent before it, whoever sends now: where [tryFinish] would answer
     * [com.ditchoom.outcome.BusyKind.Sender], the finish waits its turn in the sender's line, without suspending, and goes after
     * the sends before it. For a receiver that saw the peer's end. The default is [tryFinish], answer ignored.
     */
    @InternalQuicApi
    fun finishOwed() {
        tryFinish()
    }

    /** What the library's own protocols write through. */
    @InternalQuicApi
    val seam: QuicSendSeam
}

/**
 * Receives a stream's bytes without suspending, registered once with [QuicReceiveStream.receive]. The library calls it
 * on the connection's handler lane: never on the network loop, never on two threads at once, and never at the same time
 * as another handler of the same connection.
 *
 * The bytes [onBytes] is given are lent: they are the stream's own receive buffer, valid only until [onBytes] returns.
 * Copy or decode what must outlive the call. Reply from inside with [QuicSendStream.trySend], which does not suspend.
 *
 * Blocking in [onBytes] holds the stream back, not the network: the stream reads nothing more until [onBytes] returns,
 * so its flow-control window stays shut and the peer can send only what the window already allows. It also holds the
 * connection's handler lane, so the connection's other handlers wait; handlers of other connections do not.
 */
interface QuicStreamReceiver {
    /**
     * Where the next [onBytes] runs, asked on the network loop with [held] showing the bytes it would be given (peek, do not
     * move them) and answered at once. The default is [ReceiverPlace.Handlers], this interface's rule above.
     * [ReceiverPlace.Loop] runs [onBytes] on the loop's own thread in the pass that read the bytes, so what it queues with
     * [QuicSendStream.trySend] leaves in that same pass: for a callback that is quick and never blocks, since while it runs no
     * connection on the loop is served. The loop times it and reports one that held the loop past its turn.
     */
    fun placeFor(held: ReadBuffer): ReceiverPlace = ReceiverPlace.Handlers

    /**
     * The stream's next bytes: what an earlier call or read left, then everything that arrived since.
     * Lent: valid until this returns. Take what you can by reading [bytes] forward; its position when this returns says how much was taken.
     * The rest is offered again: at once when this call took some, else with the next bytes that arrive or once the
     * stream's own send queue makes room. Until the rest is taken, the peer is held back by flow control.
     */
    fun onBytes(bytes: ReadBuffer)

    /** No more bytes will come, as [end] says. Called once, last; not called after [QuicReceiveStream.stop]. */
    fun onEnd(end: End)
}

/** Where a [QuicStreamReceiver] is called. */
enum class ReceiverPlace {
    /** On the connection's handler lane: the default, where code may take its time. */
    Handlers,

    /** On the network loop's thread, in the pass that read the bytes: only for a callback that is quick and never blocks. */
    Loop,
}

/** What [QuicReceiveStream.receive] came to. */
sealed interface StreamReceive {
    /** The receiver is called for every byte from here on. */
    data object Receiving : StreamReceive

    sealed interface NotReceiving : StreamReceive {
        /** A read or another receiver has the stream: a stream has one reader at a time. */
        data object AlreadyReading : NotReceiving

        /** An early stream not marked replay-safe, before the handshake is confirmed: call [QuicReceiveStream.markReplaySafe] or wait. */
        data object NotReplaySafe : NotReceiving

        /** The stream gives no more, as [end] says. */
        @Value
        class Ended(
            val end: End,
        ) : NotReceiving {
            override fun toString(): String = "Ended($end)"
        }
    }
}

/**
 * The receiving direction of a stream. Read it as every [ByteIn], with [read][com.ditchoom.io.read],
 * [readEach][com.ditchoom.io.readEach], [receive][com.ditchoom.io.receive] and
 * [receiveEach][com.ditchoom.io.receiveEach]; nothing blocks a thread, and all of it is safe from a main thread.
 *
 * While no read waits, the peer is held back by flow control. Bytes a read keeps are the stream's own buffer, which grows to
 * hold a message larger than the stream's window, so a peer is never left waiting for a reader that waits for it.
 *
 * Reads end with [com.ditchoom.outcome.End.PeerFinished], [com.ditchoom.outcome.End.PeerReset] with the peer's
 * [QuicAppErrorCode], how the connection ended, or, after our own [stop], [com.ditchoom.outcome.End.WeReset]. A stream whose
 * messages cannot be read on is stopped with [QuicAbortCodes.brokenFrame].
 *
 * On a [QuicStreamOrigin.Early] stream not marked replay-safe, the first read waits for the handshake to be confirmed.
 */
@OptIn(InternalSocketApi::class)
@SubclassOptInRequired(InternalSocketApi::class)
interface QuicReceiveStream :
    QuicIncomingStream,
    ByteIn {
    /** Whether what arrives on this stream can be a 0-RTT replay. */
    val origin: QuicStreamOrigin

    /**
     * Lets reads of a [QuicStreamOrigin.Early] stream run before the handshake is confirmed. Call it only when handling
     * the stream's bytes twice is harmless. Nothing changes on a [QuicStreamOrigin.Confirmed] stream.
     */
    fun markReplaySafe()

    /** Reads no more and tells the peer to stop sending, with [code] (STOP_SENDING). Once only. */
    fun stop(code: QuicAppErrorCode)

    /**
     * Hands every byte of this stream from here on to [receiver], on the connection's handler lane, with no suspension:
     * see [QuicStreamReceiver] for which thread calls it, how long its bytes live and what blocking in it does. Once per
     * stream; a stream with a receiver takes no read. Safe from any thread.
     */
    fun receive(receiver: QuicStreamReceiver): StreamReceive

    /** What the library's own protocols read through. */
    @InternalQuicApi
    val seam: QuicReadSeam
}

/**
 * A bidirectional stream, and the scope of its block: it is both a [ByteIn] and a [ByteOut], so inside `openStream { }` every
 * read and send verb is called as it is on a socket, and its two directions stay reachable as [send] and [receive].
 *
 * ```
 * connection.openStream { send(request); finish(); readEach { readInto(out) } }
 * ```
 *
 * A unidirectional stream is only its side: [QuicSendStream] is a [ByteOut], [QuicReceiveStream] a [ByteIn].
 */
@OptIn(InternalIoApi::class)
interface QuicStream :
    QuicIncomingStream,
    ByteIn,
    ByteOut {
    val send: QuicSendStream
    val receive: QuicReceiveStream

    override val readPolicy: Deadline get() = receive.readPolicy

    override val maxFrameBytes: ByteCount get() = receive.maxFrameBytes

    @InternalIoApi
    override val scopedReads: ScopedReads get() = receive.scopedReads

    override val writePolicy: Deadline get() = send.writePolicy

    @InternalIoApi
    override val scopedSends: ScopedSends get() = send.scopedSends

    /** Ends the sending direction after the sends made before it, as [QuicSendStream.finish] does. */
    suspend fun finish(): Outcome<Unit> = send.finish()

    /** Abandons the sending direction with [code], as [QuicSendStream.reset] does. */
    fun reset(code: QuicAppErrorCode) = send.reset(code)

    /** Reads no more and tells the peer to stop sending, with [code], as [QuicReceiveStream.stop] does. */
    fun stop(code: QuicAppErrorCode) = receive.stop(code)

    operator fun component1(): QuicSendStream = send

    operator fun component2(): QuicReceiveStream = receive
}

/**
 * Which streams a connection lets its peer open, set in [QuicOptions.incomingStreams]: the one source of the stream
 * limits an endpoint advertises (RFC 9000 `initial_max_streams_bidi` and `_uni`).
 */
sealed interface IncomingStreams {
    /**
     * [Refuse] on a client and [Accept] with its defaults on a server: the default.
     */
    data object ByRole : IncomingStreams

    /** The peer is told it may open no stream: both limits are advertised as zero, so none arrives and nothing is held. */
    data object Refuse : IncomingStreams

    /**
     * The peer may have [bidirectional] streams and [unidirectional] streams open at once. Streams that arrive before
     * [QuicConnection.handleStreams] is called wait for it, within these limits.
     */
    @Value
    class Accept(
        val bidirectional: QuicStreamLimit = QuicStreamLimit.Default,
        val unidirectional: QuicStreamLimit = QuicStreamLimit.Default,
    ) : IncomingStreams
}

/** How many streams of one kind a peer may have open at once. */
@JvmInline
value class QuicStreamLimit(
    val streams: UInt,
) {
    companion object {
        val Default = QuicStreamLimit(100u)
    }
}

/**
 * The application error codes the library resets a stream with when it must do so itself. They are the application
 * protocol's codes, so the protocol chooses them.
 */
class QuicAbortCodes(
    /** A stream whose handler threw. */
    val handlerFailed: QuicAppErrorCode = QuicAppErrorCode(0x2L),
    /** A sending direction whose write stopped part way. */
    val writeCut: QuicAppErrorCode = QuicAppErrorCode(0x0L),
    /** A stream that carried a frame a receive refused: the receive stops it with this code. */
    val brokenFrame: QuicAppErrorCode = QuicAppErrorCode(0x1L),
    /** A receiving direction its handler returned from before reading it to the end. */
    val leftUnread: QuicAppErrorCode = QuicAppErrorCode(0x0L),
) {
    override fun equals(other: Any?): Boolean =
        other is QuicAbortCodes &&
            handlerFailed == other.handlerFailed &&
            writeCut == other.writeCut &&
            brokenFrame == other.brokenFrame &&
            leftUnread == other.leftUnread

    override fun hashCode(): Int =
        ((handlerFailed.hashCode() * 31 + writeCut.hashCode()) * 31 + brokenFrame.hashCode()) * 31 + leftUnread.hashCode()
}
