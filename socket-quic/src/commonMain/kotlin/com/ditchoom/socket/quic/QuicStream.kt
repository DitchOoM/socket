package com.ditchoom.socket.quic

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import kotlin.jvm.JvmInline

/**
 * A stream the peer opened, as [QuicConnection.handleStreams] hands it over: a [QuicStream] with both directions, or a
 * [QuicReceiveStream] the peer only sends on.
 */
sealed interface QuicIncomingStream {
    val id: QuicStreamId
}

/**
 * The sending direction of a stream. Every call suspends, never blocks a thread, and is safe from a main thread.
 *
 * A write that is not [StreamWrite.Written] ends this direction: every later [write], [writeAndFinish] and [finish]
 * answers the same [StreamWrite.NotWritten] at once. So a sender may write without looking and read [finish]'s answer.
 * [StreamWrite.NotWritten.SenderBusy] and [StreamWrite.NotWritten.TooLarge] are the exceptions: they end nothing.
 *
 * A stream has one sender at a time. [write], [writeAndFinish], [finish], [trySend], [tryFinish], [send],
 * [sendAndFinish] and [StreamSend.NotSent.WindowFull.awaitRoom] each hold it from call to return, a write that waits for
 * room included; one made while another holds it does not wait: it queues nothing and answers
 * [StreamWrite.NotWritten.SenderBusy], [StreamSend.NotSent.SenderBusy], or [LentSend.NotSent] with
 * [StreamSend.NotSent.SenderBusy] and the buffer the caller's, untouched. [lend] and [reset] are not sends and are never
 * refused.
 */
interface QuicSendStream {
    val id: QuicStreamId

    /** How long a write waits for the peer's flow control when the call names no other policy. */
    val writePolicy: WritePolicy

    /**
     * Writes every remaining byte of [bytes], suspending while the stream's send queue has no room: [trySend] in a loop
     * with [StreamSend.NotSent.WindowFull.awaitRoom]. The queue holds a copy, so [bytes] may be any memory, and it stays
     * the caller's. With [SendEnd.Finish] our FIN follows the last of them, as [writeAndFinish] sends it. After [finish],
     * [writeAndFinish] or [reset] it answers [StreamWrite.NotWritten.Finished].
     */
    suspend fun write(
        bytes: ReadBuffer,
        end: SendEnd = SendEnd.More,
        policy: WritePolicy = writePolicy,
    ): StreamWrite

    /**
     * Encodes [value] with [encoder] on the caller's thread and queues all of it, or nothing: never suspends, never blocks,
     * and is safe from any thread. [value] is read and never moved. With [SendEnd.Finish] our FIN follows its bytes.
     *
     * A value whose encoding needs more than the stream takes for one value is [StreamSend.NotSent.TooLarge], and nothing
     * is queued. [encoder] may run more than once for one value, so it must not change it, and it must not suspend or
     * block. An exception [encoder] throws is rethrown unchanged, with nothing queued and the stream as it was.
     */
    fun <T> trySend(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd = SendEnd.More,
    ): StreamSend

    /**
     * [trySend] of [value], waiting for room as [policy] allows: all of it is queued, or none. Cancellation is checked
     * before [encoder] runs and while the send waits; the encode itself does not suspend.
     */
    suspend fun <T> send(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd = SendEnd.More,
        policy: WritePolicy = writePolicy,
    ): StreamWrite

    /**
     * [write], then [finish], with the stream's end carried by the last bytes: a message that fits one packet leaves in
     * one.
     */
    suspend fun writeAndFinish(
        buffer: ReadBuffer,
        policy: WritePolicy = writePolicy,
    ): StreamWrite

    /**
     * Ends this direction: the peer reads everything written, then the end. Answers [StreamWrite.Written] when every
     * write before it was, and the failure that ended this direction otherwise. Finishing twice answers the same.
     */
    suspend fun finish(): StreamWrite

    /** Abandons this direction with [code] (RESET_STREAM): the peer may never read what was written. Once only. */
    fun reset(code: QuicAppErrorCode)

    /**
     * Queues as much of [bytes] as the stream's send queue has room for, and returns at once: never suspends, never
     * blocks, and is safe from any thread, a [QuicStreamReceiver]'s callback included. [bytes] moves past what was taken
     * and stays the caller's; the queue holds a copy. [write] is this in a loop with [StreamSend.NotSent.WindowFull.awaitRoom].
     * Made while another call sends on this stream, it takes nothing and answers [StreamSend.NotSent.SenderBusy].
     */
    fun trySend(bytes: ReadBuffer): StreamSend

    /** Queues our FIN after the bytes queued before it, and returns at once, as [trySend] does. */
    fun tryFinish(): StreamSend

    /**
     * [trySend] of the stream's [lastBytes] with our FIN: when all of them fit, the FIN is queued in the same step, so it
     * leaves with them, in their packet. When only some fit, the FIN is not queued: the answer is
     * [StreamSend.NotSent.WindowFull] and the call is made again with the rest. [writeAndFinish] is this in a loop.
     */
    fun tryFinish(lastBytes: ReadBuffer): StreamSend

    /**
     * A buffer of at least [size] bytes from the connection's pool, empty and ready to be written. Fill it, flip it with
     * `resetForRead()`, and hand its remaining bytes over with [send] or [trySend]: the stream sends them from that
     * memory, with no copy, and returns it to the pool once the QUIC stack took them. A buffer the stream refused comes
     * back in [LentSend.NotSent]. Never suspends, safe from any thread.
     */
    fun lend(size: Int): LentBuffer

    /**
     * Hands [lent] over whole when the send queue has room, and returns at once, as [trySend] does: [LentSend.Sent] and
     * the buffer is the stream's, or [LentSend.NotSent] with the buffer the caller's again, untouched.
     */
    fun trySend(lent: LentBuffer): LentSend

    /** [trySend] of [lent] with our FIN after its bytes, as [tryFinish] with last bytes does. */
    fun tryFinish(lent: LentBuffer): LentSend

    /**
     * Hands [lent] over whole, suspending while the send queue has no room: [trySend] with
     * [StreamSend.NotSent.WindowFull.awaitRoom]. No room before [policy]'s deadline answers [LentSend.NotSent] with
     * [StreamSend.NotSent.WindowFull] and leaves the direction open. A cancelled send returns [lent] to the pool.
     */
    suspend fun send(
        lent: LentBuffer,
        policy: WritePolicy = writePolicy,
    ): LentSend

    /** [send] of [lent] with our FIN after its bytes: [LentSend.Sent] once both are queued. [finish] waits for the FIN to be taken. */
    suspend fun sendAndFinish(
        lent: LentBuffer,
        policy: WritePolicy = writePolicy,
    ): LentSend
}

/**
 * A send buffer [QuicSendStream.lend] lent: [bytes] is the caller's to fill until it is handed over, then the stream's.
 * Touching [bytes] after a [LentSend.Sent] is a misuse: once the stream returned it to the pool, every use throws.
 */
@JvmInline
value class LentBuffer
    @InternalQuicApi
    constructor(
        val bytes: PlatformBuffer,
    )

/** What handing a [LentBuffer] to a stream came to: taken whole, or refused whole with the buffer back. */
sealed interface LentSend {
    /** The stream took the buffer: it sends its bytes, in order after those before them, then returns it to the pool. */
    data object Sent : LentSend

    /** The stream took none of it: [lent] is the caller's again, its position where it was; [why] says why. */
    data class NotSent(
        val lent: LentBuffer,
        val why: StreamSend.NotSent,
    ) : LentSend {
        override fun toString(): String = "NotSent($why)"
    }
}

/**
 * What a [QuicSendStream.trySend] or [QuicSendStream.tryFinish] came to. Each is made once per stream, so a sender that
 * is told again and again allocates nothing; only [NotSent.WindowFull.awaitRoom] suspends.
 *
 * ```
 * when (val r = send.trySend(bytes)) {
 *     StreamSend.Sent -> Unit
 *     is StreamSend.NotSent.WindowFull -> r.awaitRoom()   // bytes moved past what was taken; send the rest after
 *     StreamSend.NotSent.SenderBusy -> Unit               // another call sends on this stream; nothing was taken
 *     is StreamSend.NotSent.TooLarge -> split(r.maxBytes)  // a value that can never go as one; nothing was taken
 *     is StreamSend.NotSent.Over -> stop(r)               // Finished, PeerStopped or ConnectionEnded
 * }
 * ```
 */
sealed interface StreamSend {
    /** Every byte was queued, in order after the bytes queued before them, or the FIN was. */
    data object Sent : StreamSend

    sealed interface NotSent : StreamSend {
        /**
         * The send queue had room for part of the bytes or for none: the buffer moved past what was taken. Wait with
         * [awaitRoom] and send the rest, or stop. The queue empties as the peer's flow control and the congestion
         * window let the connection send.
         */
        data class WindowFull(
            private val room: StreamRoomWait,
        ) : NotSent {
            /**
             * Suspends until the send queue has room again, the direction is over, or [policy]'s deadline passes. A
             * passed deadline leaves the direction open: what was queued still goes. The wait holds the stream's sender;
             * made while another call holds it, it answers [StreamRoom.Room] at once and the send made next answers
             * [SenderBusy].
             */
            suspend fun awaitRoom(policy: WritePolicy = WritePolicy.UntilClosed): StreamRoom = room.awaitRoom(policy)
        }

        /**
         * Another call sends on this stream: a stream has one sender at a time. Nothing was taken, the bytes did not
         * move, and the direction and the other call go on as they were.
         */
        data object SenderBusy : NotSent

        /**
         * The value can never be queued as one: its encoding needs [neededBytes], more than the [maxBytes] the stream takes
         * for one value. Nothing was queued and the direction stays open.
         */
        data class TooLarge(
            val neededBytes: Int,
            val maxBytes: Int,
        ) : NotSent

        /** The direction is over: nothing more is queued, ever. */
        sealed interface Over : NotSent

        /** This side ended the direction: it finished or reset it. */
        data object Finished : Over

        /** The peer asked this side to stop sending, with [code] (STOP_SENDING). */
        data class PeerStopped(
            val code: QuicAppErrorCode,
        ) : Over {
            override fun toString(): String = "PeerStopped($code)"
        }

        /** The connection ended, or passed its close point, with [end]. */
        data class ConnectionEnded(
            val end: QuicConnectionEnd,
        ) : Over {
            override fun toString(): String = "ConnectionEnded($end)"
        }
    }
}

/** What [StreamSend.NotSent.WindowFull.awaitRoom] came to. */
sealed interface StreamRoom {
    /** The send queue has room: send again. */
    data object Room : StreamRoom

    /** The deadline passed first; the direction is still open. */
    data object DeadlinePassed : StreamRoom

    /** The direction is over, as [why] says. */
    data class Over(
        val why: StreamSend.NotSent.Over,
    ) : StreamRoom {
        override fun toString(): String = "Over($why)"
    }
}

/** How a stream waits for room in its send queue; what [StreamSend.NotSent.WindowFull.awaitRoom] calls. */
fun interface StreamRoomWait {
    suspend fun awaitRoom(policy: WritePolicy): StreamRoom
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
     * The stream's next bytes: what an earlier call or a [readKeeping] left, then everything that arrived since.
     * Lent: valid until this returns. Take what you can by reading [bytes] forward; its position when this returns says how much was taken.
     * The rest is offered again: at once when this call took some, else with the next bytes that arrive or once the
     * stream's own send queue makes room. Until the rest is taken, the peer is held back by flow control.
     */
    fun onBytes(bytes: ReadBuffer)

    /** No more bytes will come, as [end] says. Called once, last; not called after [QuicReceiveStream.stop]. */
    fun onEnd(end: ScopedRead.End)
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
        data class Ended(
            val end: ScopedRead.End,
        ) : NotReceiving {
            override fun toString(): String = "Ended($end)"
        }
    }
}

/** The receiving direction of a stream. Every call suspends, never blocks a thread, and is safe from a main thread. */
interface QuicReceiveStream : QuicIncomingStream {
    /** How long a read waits for bytes when the call names no other policy. */
    val readPolicy: ReadPolicy

    /** Whether what arrives on this stream can be a 0-RTT replay. */
    val origin: QuicStreamOrigin

    /**
     * Lets reads of a [QuicStreamOrigin.Early] stream run before the handshake is confirmed. Call it only when handling
     * the stream's bytes twice is harmless. Nothing changes on a [QuicStreamOrigin.Confirmed] stream.
     */
    fun markReplaySafe()

    /**
     * The core [read] is inlined over; an application calls [read]. Waits for the stream's next bytes and answers
     * either the [ReadBuffer] they are in, which [read] hands to [readDone] once its block returns, or the
     * [ScopedRead.NoData] that says why none came. It answers one of the two as a plain reference, not as a
     * [ScopedRead], because Kotlin boxes a value class returned across a suspension: that would be an object per read.
     *
     * @throws QuicStreamClosedException after [stop].
     * @throws QuicStreamReadException with [QuicStreamReadError.ReadInProgress] for a read made while another is out,
     *   its block included.
     */
    suspend fun readNext(policy: ReadPolicy): Any

    /** The core [read] is inlined over: [read]'s block is done with [bytes], which [readNext] answered. */
    fun readDone(bytes: ReadBuffer)

    /**
     * The core [readKeeping] is inlined over; an application calls [readKeeping]. [readNext], answering once the
     * stream has [atLeast] bytes in one piece, the ones it keeps counted, or its end: with fewer kept than [atLeast],
     * the end is answered and they stay kept.
     */
    suspend fun readNextKeeping(
        policy: ReadPolicy,
        atLeast: ReadAtLeast,
    ): Any

    /**
     * The core [readKeeping] is inlined over: its block is done with [bytes], which [readNextKeeping] answered. The
     * stream keeps what is left of them after their position.
     */
    fun readKept(bytes: ReadBuffer)

    /**
     * The core [receive] is inlined over; an application calls [receive]. Waits for the stream's next whole frame, as
     * [framing] finds its end, held in one piece up to [maxFrameBytes], and answers what [decoder] made of it, or the
     * [ScopedRead.NoData] that says why there is none. A value that is null, a [ScopedRead.NoData] or a [ScopedRead] is
     * answered as [ScopedRead.data] of it. The frame's bytes are the block's until [receiveDone].
     *
     * @throws QuicStreamClosedException after [stop].
     * @throws QuicStreamReadException with [QuicStreamReadError.ReadInProgress] for a read made while another is out,
     *   its block included.
     */
    suspend fun receiveNext(
        decoder: Decoder<*>,
        framing: FrameDetector,
        maxFrameBytes: Int,
        policy: ReadPolicy,
    ): Any

    /**
     * The core [receive] is inlined over: its block is done with the frame [receiveNext] answered. The stream keeps the
     * bytes after the frame. Nothing happens when no frame is held.
     */
    fun receiveDone()

    /** Reads no more and tells the peer to stop sending, with [code] (STOP_SENDING). Once only. */
    fun stop(code: QuicAppErrorCode)

    /**
     * Hands every byte of this stream from here on to [receiver], on the connection's handler lane, with no suspension:
     * see [QuicStreamReceiver] for which thread calls it, how long its bytes live and what blocking in it does. Once per
     * stream; a stream with a receiver takes no [read]. Safe from any thread.
     */
    fun receive(receiver: QuicStreamReceiver): StreamReceive
}

/**
 * A bidirectional stream: its two directions, each used on its own.
 *
 * ```
 * val (send, receive) = connection.openStream().getOrElse { why -> return failed(why) }
 * ```
 */
interface QuicStream : QuicIncomingStream {
    val send: QuicSendStream
    val receive: QuicReceiveStream

    operator fun component1(): QuicSendStream = send

    operator fun component2(): QuicReceiveStream = receive
}

/**
 * Waits for the stream's next bytes and runs [block] on them. The buffer is the stream's and is valid only while
 * [block] runs: copy or decode what must outlive it. Bytes [block] leaves unread are dropped; [readKeeping] keeps
 * them. Inline, so [block] is no object and its result is not boxed; [block] may suspend.
 *
 * A stream has one reader at a time. On a [QuicStreamOrigin.Early] stream not marked replay-safe, the first read
 * waits for the handshake to be confirmed. While no read waits, nothing is read off the stream, so the peer is held
 * back by flow control until the next read.
 *
 * @throws QuicStreamClosedException after [QuicReceiveStream.stop].
 * @throws QuicStreamReadException with [QuicStreamReadError.ReadInProgress] for a read made while another is out,
 *   its block included.
 */
suspend inline fun <R> QuicReceiveStream.read(
    policy: ReadPolicy = readPolicy,
    block: (ReadBuffer) -> R,
): ScopedRead<R> =
    ScopedRead<ReadBuffer>(readNext(policy)).fold(
        { bytes ->
            try {
                ScopedRead.data(block(bytes))
            } finally {
                readDone(bytes)
            }
        },
        { ScopedRead.noData(it) },
    )

/**
 * [read], but the stream keeps the bytes [block] leaves unread: a block takes bytes by reading the buffer forward, and
 * its position when [block] returns says how many it took, as a [QuicStreamReceiver]'s does. The rest is never
 * dropped and never copied: it is the start of what the stream's next reader is shown, whether that is a
 * [readKeeping], a [read] or a [QuicStreamReceiver] registered after, with the bytes that arrived since after it in
 * the same buffer. A block that throws took what its position says.
 *
 * [block] runs once the stream has [atLeast] bytes in one piece, the kept ones counted. So a parser that met part of
 * a frame leaves it and asks for more with [ReadAtLeast.moreThan], or for the frame's size with [ReadAtLeast.of],
 * and is not run again for the bytes it already left.
 *
 * The stream's end is answered once no bytes are kept, or to a read that needs more than are: [ScopedRead.End] then
 * says the stream will never have [atLeast] bytes in one piece, and the kept bytes stay for a read that needs no
 * more than there are. After the connection's end, the bytes it held are shown a piece at a time and are not joined.
 * A deadline that passes keeps what arrived.
 *
 * Kept bytes hold the peer back by flow control as unread ones do, and go with the stream: [QuicReceiveStream.stop]
 * and the end of the handler that owns the stream drop them.
 *
 * @throws QuicStreamClosedException after [QuicReceiveStream.stop].
 * @throws QuicStreamReadException with [QuicStreamReadError.ReadInProgress] for a read made while another is out,
 *   its block included.
 */
suspend inline fun <R> QuicReceiveStream.readKeeping(
    policy: ReadPolicy = readPolicy,
    atLeast: ReadAtLeast = ReadAtLeast.Any,
    block: (ReadBuffer) -> R,
): ScopedRead<R> =
    ScopedRead<ReadBuffer>(readNextKeeping(policy, atLeast)).fold(
        { bytes ->
            try {
                ScopedRead.data(block(bytes))
            } finally {
                readKept(bytes)
            }
        },
        { ScopedRead.noData(it) },
    )

/**
 * How many bytes a [readKeeping] waits to have in one piece before its block runs: from one to [MAX_BYTES], so a
 * stream can always hold them. A frame larger than [MAX_BYTES] is taken in parts.
 */
@JvmInline
value class ReadAtLeast private constructor(
    val bytes: Int,
) {
    override fun toString(): String = "ReadAtLeast($bytes)"

    companion object {
        /** The most bytes a read can wait to have in one piece. */
        const val MAX_BYTES: Int = 16_384

        /** Whatever the stream has: a read with kept bytes runs its block at once. */
        val Any: ReadAtLeast = ReadAtLeast(1)

        /** [bytes] of them, held to one at least and [MAX_BYTES] at most. */
        fun of(bytes: Int): ReadAtLeast = ReadAtLeast(bytes.coerceIn(1, MAX_BYTES))

        /**
         * One byte more than the [left] a block left unread: the next read waits for bytes that block was not shown.
         * At [MAX_BYTES] kept, the block is shown them again at once and must take some.
         */
        fun moreThan(left: Int): ReadAtLeast = of(left.coerceAtMost(MAX_BYTES - 1) + 1)
    }
}

/** Runs [block] on each chunk of the stream until a read has no bytes, and returns why it had none. */
suspend inline fun QuicReceiveStream.readEach(block: (ReadBuffer) -> Unit): ScopedRead.NoData {
    while (true) {
        read(block = block).fold({ }, { return it })
    }
}

/** What a write on a [QuicSendStream] came to. No outcome of a write is an exception. */
sealed interface StreamWrite {
    /** The QUIC stack took every byte, and the stream's end when the call asked for it. */
    data object Written : StreamWrite

    /**
     * Not everything was taken: the sending direction is over, or, with [SenderBusy] or [TooLarge], this call took nothing
     * and the direction goes on.
     */
    sealed interface NotWritten : StreamWrite {
        /**
         * Another call sends on this stream: a stream has one sender at a time. Nothing was taken, the buffer did not
         * move, and the direction and the other call go on as they were: this answer ends nothing.
         */
        data object SenderBusy : NotWritten

        /**
         * The value can never be written as one: its encoding needs [neededBytes], more than the [maxBytes] the stream takes
         * for one value. Nothing was taken and the direction stays open, as [StreamSend.NotSent.TooLarge] says.
         */
        data class TooLarge(
            val neededBytes: Int,
            val maxBytes: Int,
        ) : NotWritten

        /**
         * This side already ended the direction, by [QuicSendStream.finish], [QuicSendStream.writeAndFinish] or
         * [QuicSendStream.reset]: nothing was queued, as [StreamSend.NotSent.Finished] answers [QuicSendStream.trySend].
         */
        data object Finished : NotWritten

        /** The peer asked this side to stop sending, with [code] (STOP_SENDING). */
        data class PeerStopped(
            val code: QuicAppErrorCode,
        ) : NotWritten {
            override fun toString(): String = "PeerStopped($code)"
        }

        /** The connection ended, or passed its close point, with [end]. */
        data class ConnectionEnded(
            val end: QuicConnectionEnd,
        ) : NotWritten {
            override fun toString(): String = "ConnectionEnded($end)"
        }

        /**
         * The write's deadline passed after the QUIC stack took [bytesTaken] bytes of it. The direction was reset, so the
         * peer never reads the part as the whole.
         */
        data class DeadlinePassed(
            val bytesTaken: Long,
        ) : NotWritten {
            override fun toString(): String = "DeadlinePassed($bytesTaken)"
        }
    }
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
    data class Accept(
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
