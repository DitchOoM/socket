package com.ditchoom.quic

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.io.ByteLink
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlin.jvm.JvmInline

// The stream calls HTTP/3 and WebTransport are written on, with the answers they branch on, until they move to the verbs
// of every link. An application reads and sends with `read`, `receive` and `send`.

/** A stream whose connection makes a link of it that runs inside the connection: its calls change no threads and copy nothing twice. */
@InternalQuicApi
@InternalIoApi
interface QuicLinkedStream {
    /**
     * Gives the stream, which nothing was read from or sent on, to a link for good, and runs [block] on it, on a dispatcher
     * of the connection's own that every coroutine using the link must stay on. [block] closes the link. It must not block a
     * thread: the connection waits for each of its steps.
     */
    suspend fun <R> onLink(block: suspend (ByteLink) -> R): R
}

/** A stream's reads, below the verbs: one reader at a time, its bytes the stream's own buffer. */
@InternalQuicApi
interface QuicReadSeam {
    val id: QuicStreamId

    /** How long a read waits for bytes when the call names no other policy. */
    val readPolicy: Deadline

    /** The clock the waits of this stream's reads are measured on, and every [WaitEnd] given to it. */
    @OptIn(ExperimentalSansIoApi::class)
    val clock: Clock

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
    suspend fun readNext(policy: Deadline): Any

    /** The core [read] is inlined over: [read]'s block is done with [bytes], which [readNext] answered. */
    fun readDone(bytes: ReadBuffer)

    /**
     * The core [readKeeping] is inlined over; an application calls [readKeeping]. [readNext], answering once the
     * stream has [atLeast] bytes in one piece, the ones it keeps counted, or its end: with fewer kept than [atLeast],
     * the end is answered and they stay kept. It waits until [until].
     */
    suspend fun readNextKeeping(
        until: WaitEnd,
        atLeast: ReadAtLeast,
    ): Any

    /**
     * The core [readKeeping] is inlined over: its block is done with [bytes], which [readNextKeeping] answered. The
     * stream keeps what is left of them after their position.
     */
    fun readKept(bytes: ReadBuffer)

    /**
     * The core [receive] is inlined over; an application calls [receive]. Waits for the stream's next whole frame, as
     * [framing] finds its end, held in one piece up to [maxFrameBytes], until [until] however many pieces it comes in, and answers what [decoder] made of it in the
     * stream's [ReceivedFrame], or the [ScopedRead.NoData] that says why there is none. The frame's bytes, and the
     * holder's value, are the caller's until [receiveDone].
     *
     * @throws QuicStreamClosedException after [stop].
     * @throws QuicStreamReadException with [QuicStreamReadError.ReadInProgress] for a read made while another is out,
     *   its block included.
     */
    suspend fun <T> receiveNext(
        decoder: Decoder<T>,
        framing: FrameDetector,
        maxFrameBytes: ByteCount,
        until: WaitEnd,
    ): NextFrame<T>

    /**
     * The core [receive] is inlined over: its block is done with the frame [receiveNext] answered. The stream keeps the
     * bytes after the frame. Nothing happens when no frame is held.
     */
    fun receiveDone()

    /** Reads no more and tells the peer to stop sending, with [code]. */
    fun stop(code: QuicAppErrorCode)

    /**
     * [stop], but not before the stream was found empty: a read waiting now is woken to look once at what the stream holds,
     * and takes it (bytes, the peer's FIN or reset) when there is something; only a stream that held nothing is stopped.
     * A read that has begun but not yet waited does the same when it waits. A stop drops what the stream holds; this keeps
     * what arrived for the read that is out. The default is [stop], for a stream that holds nothing apart from its reader.
     */
    fun stopAfterLooking(code: QuicAppErrorCode) = stop(code)

    companion object {
        /** The most bytes a stream holds for one frame a receive takes: a bound over it is [QuicFrameFailure.BoundOutOfRange]. */
        const val MAX_FRAME_BYTES: Int = (1 shl 24) - 1
    }
}

/** A stream's sends, below the verbs: one sender at a time, another meanwhile answered [NotNow.SenderBusy]. */
@InternalQuicApi
interface QuicSendSeam {
    val id: QuicStreamId

    /** How long a write waits for the peer's flow control when the call names no other policy. */
    val writePolicy: Deadline

    /**
     * After a message of an app's, taken whole: whether the others on the caller's thread run now, for which [giveTurn] is called.
     * No call below gives a turn, as it may be given a part of a message ([com.ditchoom.io.chunk.InlineRun]).
     */
    fun turnDue(): Boolean

    suspend fun giveTurn()

    /** Writes all of [bytes], which are read in place and never moved; with [SendEnd.Finish] our FIN goes with the last. */
    suspend fun write(
        bytes: ReadBuffer,
        end: SendEnd = SendEnd.More,
        policy: Deadline = writePolicy,
    ): StreamWrite

    /** Queues all of [value], or nothing, and returns at once. */
    fun <T> tryWriteValue(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd = SendEnd.More,
    ): StreamSend

    /** [tryWriteValue] of raw bytes, which are not moved. */
    fun tryWriteValue(
        bytes: ReadBuffer,
        end: SendEnd = SendEnd.More,
    ): StreamSend = tryWriteValue(bytes, Bytes, end)

    /** [tryWriteValue], waiting for room as [policy] allows. */
    suspend fun <T> writeValue(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd = SendEnd.More,
        policy: Deadline = writePolicy,
    ): StreamWrite

    /** Ends this direction after everything written, waiting as [policy] allows until our FIN left the queue; the direction is reset once the bound passed. */
    suspend fun writeEnd(policy: Deadline = writePolicy): StreamWrite

    /** Queues our FIN and returns at once. */
    fun tryWriteEnd(): StreamSend

    /** Abandons this direction with [code]. */
    fun reset(code: QuicAppErrorCode)

    /**
     * The block that had this direction was cancelled: it is reset with [code] once what was written is acknowledged, or at the write bound. One
     * that is finished, or was asked to finish, keeps its FIN. The rule of every QUIC stream's block, whatever protocol runs in it.
     */
    fun resetUnfinished(code: QuicAppErrorCode)

    /**
     * Asked once this direction is over, by a [reset], a passed deadline or the peer's stop: runs [then] when no byte of what was queued
     * was ever handed to the QUIC stack. The peer then has none of it, and of a stream this side opened it never hears at all, not even of
     * the reset. Where a byte went, or the connection ended, [then] does not run. It runs inside the connection, on its loop: it must
     * return at once. Never suspends.
     */
    fun whenNothingWent(then: () -> Unit)
}

/**
 * Waits for the stream's next bytes and runs [block] on them. The buffer is the stream's and is valid only while
 * [block] runs: copy or decode what must outlive it. Bytes [block] leaves unread are dropped; [readKeeping] keeps
 * them. Inline, so [block] is no object and its result is not boxed; [block] may suspend.
 *
 * A stream has one reader at a time. While no read waits, nothing is read off the stream, so the peer is held
 * back by flow control until the next read.
 *
 * @throws QuicStreamClosedException after [QuicReadSeam.stop].
 * @throws QuicStreamReadException with [QuicStreamReadError.ReadInProgress] for a read made while another is out,
 *   its block included.
 */
@InternalQuicApi
suspend inline fun <R> QuicReadSeam.read(
    policy: Deadline = readPolicy,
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
 * The stream's end is answered as [ScopedRead.End] once no bytes are kept. A read that needs more than are is answered
 * [ScopedRead.EndedShort]: the stream will never have [atLeast] bytes in one piece, and the kept bytes stay for a read that needs
 * no more than there are. The connection's end changes none of this: what had arrived in order is read as before it, the kept bytes and those after
 * them in one piece, then the peer's FIN if it had arrived too, else [ScopedRead.End.ConnectionEnded].
 * A deadline that passes keeps what arrived.
 *
 * Kept bytes hold the peer back by flow control as unread ones do, and go with the stream: [QuicReadSeam.stop]
 * and the end of the handler that owns the stream drop them.
 *
 * @throws QuicStreamClosedException after [QuicReadSeam.stop].
 * @throws QuicStreamReadException with [QuicStreamReadError.ReadInProgress] for a read made while another is out,
 *   its block included.
 */
@OptIn(ExperimentalSansIoApi::class)
@InternalQuicApi
suspend inline fun <R> QuicReadSeam.readKeeping(
    policy: Deadline = readPolicy,
    atLeast: ReadAtLeast = ReadAtLeast.Any,
    block: (ReadBuffer) -> R,
): ScopedRead<R> =
    ScopedRead<ReadBuffer>(readNextKeeping(WaitEnd.of(policy.toDuration(), clock), atLeast)).fold(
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
@InternalQuicApi
@JvmInline
value class ReadAtLeast private constructor(
    val bytes: ByteCount,
) {
    override fun toString(): String = "ReadAtLeast($bytes)"

    companion object {
        /** The most bytes a read can wait to have in one piece. */
        val MAX_BYTES: ByteCount = 16.KiB

        /** The most bytes of one frame, or of what one reader's block leaves, that a stream holds in one piece. */
        val MAX_FRAME_BYTES: ByteCount = 16.MiB - 1.bytes

        /** Whatever the stream has: a read with kept bytes runs its block at once. */
        val Any: ReadAtLeast = ReadAtLeast(1.bytes)

        /** [bytes] of them, held to one at least and [MAX_BYTES] at most. */
        fun of(bytes: ByteCount): ReadAtLeast =
            ReadAtLeast(
                if (bytes < ONE) {
                    ONE
                } else if (bytes > MAX_BYTES) {
                    MAX_BYTES
                } else {
                    bytes
                },
            )

        /**
         * [bytes] of them in one piece, held to one at least and [MAX_FRAME_BYTES] at most: for a reader that takes a frame whole and keeps a
         * bound of its own on it. The stream's credit grows with what is asked.
         */
        fun ofFrame(bytes: ByteCount): ReadAtLeast =
            ReadAtLeast(
                if (bytes < ONE) {
                    ONE
                } else if (bytes > MAX_FRAME_BYTES) {
                    MAX_FRAME_BYTES
                } else {
                    bytes
                },
            )

        private val ONE: ByteCount = 1.bytes

        /**
         * One byte more than the [left] a block left unread: the next read waits for bytes that block was not shown.
         * At [MAX_BYTES] kept, the block is shown them again at once and must take some.
         */
        fun moreThan(left: Int): ReadAtLeast = of((left.coerceAtMost(MAX_BYTES.toIntClamped() - 1) + 1).bytes)
    }
}

/** Runs [block] on each chunk of the stream until a read has no bytes, and returns why it had none. */
@InternalQuicApi
suspend inline fun QuicReadSeam.readEach(block: (ReadBuffer) -> Unit): ScopedRead.NoData {
    while (true) {
        read(block = block).fold({ }, { return it })
    }
}

/**
 * Waits for the stream's next whole frame, as [framing] finds its end, decodes it with [decoder] in place, and runs
 * [block] on the value while the stream still holds the frame's bytes: a value that is a view of them is valid here and
 * only here. The stream's buffer grows to hold a frame in one piece, up to [maxFrameBytes]; the bytes after it stay
 * with the stream for the next read, so [receive] and [readKeeping] may take turns on one stream.
 *
 * A frame over the bound, one whose size [framing] cannot tell within it, or one [decoder] or [framing] throws on is
 * [ScopedRead.Broken] with its [QuicFrameFailure], and the stream is stopped with its connection's
 * [QuicAbortCodes.brokenFrame]. A length the peer declares over [maxFrameBytes] is refused once its prefix arrives. A
 * stream the peer finished inside a frame is [ScopedRead.Broken] with [QuicFrameFailure.Truncated]. A [maxFrameBytes]
 * outside one to [QuicReadSeam.MAX_FRAME_BYTES] is [ScopedRead.Broken] with [QuicFrameFailure.BoundOutOfRange],
 * nothing read. Every other end is a [ScopedRead.End], a reset with its code.
 *
 * @throws QuicStreamClosedException after [QuicReadSeam.stop].
 * @throws QuicStreamReadException with [QuicStreamReadError.ReadInProgress] for a read made while another is out.
 */
@OptIn(ExperimentalSansIoApi::class)
@InternalQuicApi
suspend inline fun <T, R> QuicReadSeam.read(
    decoder: Decoder<T>,
    framing: FrameDetector,
    maxFrameBytes: ByteCount,
    policy: Deadline = readPolicy,
    block: (T) -> R,
): ScopedRead<R> {
    when (val got = receiveNext(decoder, framing, maxFrameBytes, WaitEnd.of(policy.toDuration(), clock))) {
        is ScopedRead.NoData -> return ScopedRead.noData(got)
        is ReceivedFrame ->
            try {
                return ScopedRead.data(block(got.value))
            } finally {
                receiveDone()
            }
    }
}

/** The stream's next whole frame as an owned value of [codec], which finds the frame's end too; see [receive]. */
@InternalQuicApi suspend inline fun <T, C> QuicReadSeam.read(
    codec: C,
    maxFrameBytes: ByteCount,
    policy: Deadline = readPolicy,
): ScopedRead<T> where C : Decoder<T>, C : FrameDetector = read(codec, codec, maxFrameBytes, policy) { it }

/**
 * What a write on a [QuicSendSeam] came to: [Written], or a reason grouped by what to do next ([Gone], [NotNow],
 * [NeverThis]). No outcome of a write is an exception.
 */
@InternalQuicApi
sealed interface StreamWrite {
    /** The QUIC stack took every byte, and the stream's end when the call asked for it. */
    data object Written : StreamWrite

    /**
     * Not everything was taken: [Gone.Finished], [Gone.PeerStopped], [Gone.ConnectionEnded] or [Gone.DeadlinePassed]
     * end the direction; [NotNow.SenderBusy] and [NeverThis.TooLarge] took nothing and end nothing.
     */
    sealed interface NotWritten : StreamWrite
}

/**
 * What a [QuicSendSeam.tryWriteValue] or [QuicSendSeam.tryWriteEnd] came to: [Queued], or a reason grouped by what to do next
 * ([Gone], [NotNow], [NeverThis]). Each answer is made once per stream, so a sender that is told again and again
 * allocates nothing; only [NotNow.WindowFull.awaitRoom] suspends.
 */
@InternalQuicApi
sealed interface StreamSend {
    /** Every byte was queued, in order after the bytes queued before them, or the FIN was. They are not on the wire yet. */
    data object Queued : StreamSend

    /** Nothing was queued: [Gone.Finished], [Gone.PeerStopped], [Gone.ConnectionEnded], [NotNow.WindowFull], [NotNow.SenderBusy] or [NeverThis.TooLarge]. */
    sealed interface NotSent : StreamSend
}

/** What [NotNow.WindowFull.awaitRoom] came to: [Room], [DeadlinePassed], or the [Gone.Over] that ended the direction. */
@InternalQuicApi
sealed interface StreamRoom {
    /** The send queue has room: send again. */
    data object Room : StreamRoom

    /** The deadline passed first; the direction is still open. */
    data object DeadlinePassed : StreamRoom
}

/** How a stream waits for room in its send queue; what [NotNow.WindowFull.awaitRoom] calls. */
@InternalQuicApi
fun interface StreamRoomWait {
    suspend fun awaitRoom(policy: Deadline): StreamRoom
}
