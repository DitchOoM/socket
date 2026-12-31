@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:MustUseReturnValues

package com.ditchoom.quic

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.io.BidiStream
import com.ditchoom.io.ByteIn
import com.ditchoom.io.ByteOut
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.IoDsl
import com.ditchoom.io.ResettableSendStream
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.StoppableReceiveStream
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.outcome.TrySendFailed
import com.ditchoom.outcome.Value
import com.ditchoom.transport.InternalSocketApi
import kotlin.jvm.JvmInline

/**
 * A stream the peer opened, as [QuicConnection.acceptEachStream] hands it over: a [QuicStream] with both directions, or a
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
 * whole; one that passes with nothing of the message taken leaves the stream as it was. So a sender may send without looking and read [closeWrite]'s answer. [com.ditchoom.outcome.TooLarge] and
 * [com.ditchoom.outcome.Busy] took nothing and end nothing. After our own [closeWrite] or [reset], a send answers
 * [com.ditchoom.outcome.End.WeFinished] or [com.ditchoom.outcome.End.WeReset].
 *
 * A send's [com.ditchoom.io.Deadline.Within] counts the time without progress, not the whole call: its wait for its turn and for the first
 * room share the one bound, and from then on every byte of the queue the connection takes starts it anew, up to the wait for our FIN.
 * A large send to a slow reader that keeps taking goes on past the bound, and ends a bound after the last bytes taken.
 */
@IoDsl
@OptIn(InternalSocketApi::class)
@SubclassOptInRequired(InternalSocketApi::class)
interface QuicSendStream : ResettableSendStream<QuicAppErrorCode> {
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
    ): Outcome<Unit, TrySendFailed>

    /** Waits until the send queue has room, as [policy] allows; a passed deadline leaves the direction open. */
    suspend fun awaitRoom(policy: Deadline = Deadline.UntilClosed): Outcome<Unit, TransferFailed>

    /**
     * Ends this direction after the sends made before it (our FIN): the peer reads everything sent, then the end. Its failure
     * is the one that ended this direction. Closing twice answers the same.
     */
    override suspend fun closeWrite(): Outcome<Unit, TransferFailed>

    /** Abandons this direction with [code] (RESET_STREAM): the peer may never read what was sent. Once only. */
    override fun reset(code: QuicAppErrorCode)

    /**
     * Sets how this direction's queued and later bytes are scheduled against the connection's other streams (RFC 9218),
     * from the next packet on, and returns at once; safe from any thread, as [reset] is. A stream that was never
     * prioritized has the QUIC stack's own default, not [StreamPriority.Default]: state the priority of a stream whose
     * order matters. A finished or reset direction ignores it.
     */
    fun reprioritize(priority: StreamPriority)

    /** Queues our FIN after the bytes queued before it, and returns at once, as [trySend] does. */
    fun tryFinish(): Outcome<Unit, TrySendFailed>

    /**
     * Our FIN is owed after the bytes sent before it, whoever sends now: where [tryFinish] would answer
     * [com.ditchoom.outcome.BusyKind.Sender], the finish waits its turn in the sender's line, without suspending, and goes after
     * the sends before it. For a receiver that saw the peer's end. The default is [tryFinish], answer ignored.
     */
    @InternalQuicApi
    fun finishOwed() {
        val _ = tryFinish()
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
 *
 * An app implements this interface, so it is open to implementers with no opt-in: it is a callback the library calls, and a member added
 * later has a default body.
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
     * The rest is offered again: at once when this call took some, else with the next bytes or the end that arrive or once the
     * stream's own send queue makes room. Until the rest is taken, the peer is held back by flow control.
     */
    fun onBytes(bytes: ReadBuffer)

    /**
     * No more bytes will come, as [end] says. Called once, last; not called after [QuicReceiveStream.stop]. When the connection ends first, [onBytes] is
     * still called with everything that had arrived in order, and [end] is the peer's own if its FIN had arrived too. A reset by the peer drops what
     * was not handed over yet (RFC 9000 section 3.2).
     */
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
 * and
 * [readEach][com.ditchoom.io.readEach], with a decoder or without; nothing blocks a thread, and all of it is safe from a main thread.
 *
 * While no read waits, the peer is held back by flow control. Bytes a read keeps are the stream's own buffer, which grows to
 * hold a message larger than the stream's window, so a peer is never left waiting for a reader that waits for it.
 *
 * Reads end with [com.ditchoom.outcome.End.PeerFinished], [com.ditchoom.outcome.End.PeerReset] with the peer's
 * [QuicAppErrorCode], how the connection ended, or, after our own [stop], [com.ditchoom.outcome.End.WeClosed] with
 * its code, as on every stream that can be stopped. A stream whose
 * messages cannot be read on is stopped with [QuicAbortCodes.brokenFrame].
 *
 * A stream that arrived in 0-RTT is an [com.ditchoom.io.Arrival.Early] handle until the app confirms it or vouches for a replay;
 * the receive half it hands out reads at once.
 */
@OptIn(InternalSocketApi::class)
@SubclassOptInRequired(InternalSocketApi::class)
interface QuicReceiveStream :
    QuicIncomingStream,
    StoppableReceiveStream<QuicAppErrorCode> {
    /** Reads no more and tells the peer to stop sending, with [code] (STOP_SENDING). Once only. */
    override fun stop(code: QuicAppErrorCode)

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
 * ```kotlin given="connection: QuicConnection, request: ReadBuffer, out: WriteBuffer"
 * connection.openStream { write(request); closeWrite(); readEach { readInto(out) } }
 * ```
 *
 * A unidirectional stream is only its side: [QuicSendStream] is a [ByteOut], [QuicReceiveStream] a [ByteIn].
 */
@OptIn(InternalIoApi::class)
@SubclassOptInRequired(InternalSocketApi::class)
interface QuicStream :
    QuicIncomingStream,
    BidiStream,
    ResettableSendStream<QuicAppErrorCode>,
    StoppableReceiveStream<QuicAppErrorCode> {
    val send: QuicSendStream
    val receive: QuicReceiveStream

    override val readPolicy: Deadline get() = receive.readPolicy

    override val maxFrameBytes: ByteCount get() = receive.maxFrameBytes

    @InternalIoApi
    override val scopedReads: ScopedReads get() = receive.scopedReads

    override val writePolicy: Deadline get() = send.writePolicy

    @InternalIoApi
    override val scopedSends: ScopedSends get() = send.scopedSends

    /** Ends the sending direction after the sends made before it, as [QuicSendStream.closeWrite] does. */
    override suspend fun closeWrite(): Outcome<Unit, TransferFailed> = send.closeWrite()

    /** Abandons the sending direction with [code], as [QuicSendStream.reset] does. */
    override fun reset(code: QuicAppErrorCode) = send.reset(code)

    /** Sets the sending direction's priority, as [QuicSendStream.reprioritize] does. */
    fun reprioritize(priority: StreamPriority) = send.reprioritize(priority)

    /** Reads no more and tells the peer to stop sending, with [code], as [QuicReceiveStream.stop] does. */
    override fun stop(code: QuicAppErrorCode) = receive.stop(code)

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
     * [QuicConnection.acceptEachStream] is called wait for it, within these limits.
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
@Value
class QuicAbortCodes private constructor(
    /** A stream whose handler threw. */
    val handlerFailed: QuicAppErrorCode,
    /** A sending direction whose write stopped part way. */
    val writeCut: QuicAppErrorCode,
    /** A stream that carried a frame a receive refused: the receive stops it with this code. */
    val brokenFrame: QuicAppErrorCode,
    /** A receiving direction its handler returned from before reading it to the end. */
    val leftUnread: QuicAppErrorCode,
) {
    /** These codes resetting a stream whose handler threw with [code]. */
    fun withHandlerFailed(code: QuicAppErrorCode): QuicAbortCodes = QuicAbortCodes(code, writeCut, brokenFrame, leftUnread)

    /** These codes resetting a sending direction whose write stopped part way with [code]. */
    fun withWriteCut(code: QuicAppErrorCode): QuicAbortCodes = QuicAbortCodes(handlerFailed, code, brokenFrame, leftUnread)

    /** These codes stopping a stream that carried a frame a receive refused with [code]. */
    fun withBrokenFrame(code: QuicAppErrorCode): QuicAbortCodes = QuicAbortCodes(handlerFailed, writeCut, code, leftUnread)

    /** These codes stopping a receiving direction its handler left unread with [code]. */
    fun withLeftUnread(code: QuicAppErrorCode): QuicAbortCodes = QuicAbortCodes(handlerFailed, writeCut, brokenFrame, code)

    companion object {
        /** Handler failure 0x2, write cut 0x0, broken frame 0x1, left unread 0x0. */
        val Default: QuicAbortCodes =
            QuicAbortCodes(QuicAppErrorCode(0x2L), QuicAppErrorCode(0x0L), QuicAppErrorCode(0x1L), QuicAppErrorCode(0x0L))
    }
}
