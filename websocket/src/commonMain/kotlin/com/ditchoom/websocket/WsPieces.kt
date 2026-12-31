package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.io.message.Boundary
import com.ditchoom.io.message.MessageEnd
import com.ditchoom.io.message.MessageLimit

/*
 * A message read piece by piece (RFC 6455 §5.4: a message is one frame or a first frame and continuations; the carrier hands a
 * frame up as the link delivers it). The shape is io's `ReceivedMessage<K>.readEach(each: Lent.(Boundary) -> Unit): MessageEnd`
 * (socket, `io/message`), with the same names for the pieces of it that fit:
 *
 *  - `Boundary` (More, End), `MessageEnd` (Whole, Cut) and `MessageLimit` are io's own (`com.ditchoom.io.message`), not copies. io has
 *    no "first" boundary and neither does this: a piece is first when the one before it was End, and `ReceivedMessage` is already the
 *    message, so it needs no tag.
 *  - `WsPiece` is io's `Lent`: a scoped view, `copy()` to keep. io's `retain()` is not here (it hands out `ByteSegments`, an
 *    internal type of the buffer module).
 *  - `readEach` is inline over a non-suspend lambda, as io's is: the block runs in the caller's coroutine, so it may suspend, and a
 *    piece costs no allocation. Its helpers are `@PublishedApi internal` of `ReceivedMessage`.
 */

/** A lent piece, or the message it belongs to, was used after the block it was lent to: `copy()` what must outlive it. */
public class WsLentAfterScope internal constructor() : IllegalStateException() {
    override val message: String get() = "lent bytes were used after the block they were lent to: copy them inside it"
}

/**
 * One piece of a message, lent to the block of [ReceivedMessage.readEach]: the carrier's own bytes, valid only while the block runs.
 * Reading moves forward. A use after the block, during a later piece included, throws [WsLentAfterScope]. One instance serves every
 * piece of a connection: nothing is allocated to lend one.
 */
public class WsPiece internal constructor() {
    private enum class Scope { Lent, Over }

    private var scope = Scope.Over
    private var bytes: ReadBuffer = ReadBuffer.EMPTY_BUFFER

    internal fun lend(piece: ReadBuffer) {
        bytes = piece
        scope = Scope.Lent
    }

    internal fun end() {
        scope = Scope.Over
        bytes = ReadBuffer.EMPTY_BUFFER
    }

    private inline fun <R> use(op: (ReadBuffer) -> R): R {
        if (scope != Scope.Lent) throw WsLentAfterScope()
        return op(bytes)
    }

    /** Bytes not read yet. */
    public val remaining: Int get() = use { it.remaining() }

    /** The byte [offset] past the next one to read (`0 until `[remaining]); moves nothing. */
    public operator fun get(offset: Int): Byte =
        use { piece ->
            if (offset !in 0 until piece.remaining()) throw IndexOutOfBoundsException()
            piece[piece.position() + offset]
        }

    public fun readByte(): Byte = use { it.readByte() }

    public fun readShort(): Short = use { it.readShort() }

    public fun readInt(): Int = use { it.readInt() }

    public fun readLong(): Long = use { it.readLong() }

    /** The next [length] bytes as UTF-8 text. A text message's piece may end inside a character: decode a whole message, or `copy()` and join. */
    public fun readString(length: Int = remaining): String = use { it.readText(length, Utf8.Strict) }

    /** Copies as many bytes as [into] has room for, moving both; answers how many. */
    public fun readInto(into: WriteBuffer): Int =
        use { piece ->
            val count = minOf(piece.remaining(), into.remaining())
            val limit = piece.limit()
            piece.setLimit(piece.position() + count)
            into.write(piece)
            piece.setLimit(limit)
            count
        }

    /** Drops the next [count] bytes: all of them unless told otherwise. */
    public fun skip(count: Int = remaining) {
        use { piece ->
            if (count !in 0..piece.remaining()) throw IndexOutOfBoundsException()
            piece.position(piece.position() + count)
        }
    }

    /** Reads all the unread bytes into a buffer of the caller's own, ready to read, in memory from [factory]. */
    public fun copy(factory: BufferFactory = BufferFactory.Default): PlatformBuffer =
        use { piece ->
            val own = factory.allocate(piece.remaining().bytes)
            own.write(piece)
            own.resetForRead()
            own
        }

    override fun toString(): String = if (scope == Scope.Lent) "WsPiece($remaining bytes)" else "WsPiece(over)"
}

/**
 * One message being read piece by piece, lent to the block of [WebSocket.receive]: valid only while the block runs. What the block
 * leaves unread of the message is skipped, so the next [WebSocket.receive] starts at the next message. One instance serves every
 * message of a connection.
 */
public class ReceivedMessage internal constructor(
    private val inbox: Inbox,
) {
    private enum class Scope { Lent, Over }

    private enum class Reading { Pieces, Settled }

    private var scope = Scope.Over
    private var reading = Reading.Pieces
    private var limit = MessageLimit.Default
    private var kindOf = WsKind.Binary
    private var settled: MessageEnd = MessageEnd.Whole
    private val piece = WsPiece()

    internal fun begin(
        limit: MessageLimit,
        kind: WsKind,
    ) {
        this.limit = limit
        kindOf = kind
        reading = Reading.Pieces
        scope = Scope.Lent
    }

    internal fun finish() {
        scope = Scope.Over
    }

    /** The message's type, text or binary. */
    public val kind: WsKind get() = if (scope == Scope.Lent) kindOf else throw WsLentAfterScope()

    /**
     * Whether the pieces of a text message are checked UTF-8: [WsTextCheck.Checked] means each piece was validated in place before it was
     * lent (a character may still be split across two pieces, and the message ends on a boundary), so a byte parser can take the pieces
     * without a check of its own.
     */
    public val textCheck: WsTextCheck get() = if (scope == Scope.Lent) inbox.textCheck else throw WsLentAfterScope()

    /** Whether [step], which [nextPieceNow] answered, says the call must be made again in its waiting form. */
    @PublishedApi
    internal fun isNotNow(step: Any): Boolean = step === NotNow

    /**
     * The next piece's [Boundary], with the piece to be lent by [lentPiece]; or the [MessageEnd] that ended the read (the connection
     * ended first, the message passed the limit, or an earlier read of this message already ended); or [isNotNow], after which
     * [nextPieceWaiting] is called. It cannot suspend: a piece that is there costs no continuation.
     */
    @PublishedApi
    internal fun nextPieceNow(): Any {
        if (scope != Scope.Lent) throw WsLentAfterScope()
        if (reading == Reading.Settled) return settled
        return settle(inbox.nextPieceNow(limit))
    }

    /** After [nextPieceNow] answered not-now: the same, waiting for the piece. Never not-now. */
    @PublishedApi
    internal suspend fun nextPieceWaiting(): Any {
        if (scope != Scope.Lent) throw WsLentAfterScope()
        if (reading == Reading.Settled) return settled
        return settle(inbox.nextPieceWaiting(limit))
    }

    private fun settle(step: Any): Any {
        if (step is MessageEnd) {
            settled = step
            reading = Reading.Settled
        }
        return step
    }

    /** Lends the piece [nextPieceNow] answered. */
    @PublishedApi
    internal fun lentPiece(): WsPiece {
        inbox.lend(piece)
        return piece
    }

    /** The lent piece, which had [boundary], is given back: its bytes are free for the carrier, which is woken. */
    @PublishedApi
    internal fun pieceDone(boundary: Boundary) {
        piece.end()
        inbox.pieceReturned(boundary)
        if (boundary == Boundary.End) {
            settled = MessageEnd.Whole
            reading = Reading.Settled
        }
    }
}

/**
 * Reads the message's pieces in turn, each lent in place to [each] with its [Boundary]: no copy, one piece held at a time, and the
 * connection gives the next piece's room back when [each] returns. The answer is [MessageEnd.Whole] once the piece with
 * [Boundary.End] was read, or [MessageEnd.Cut] when the connection ended first or the message passed the limit. A second call after
 * either answers the same again. Inline, like io's: [each] runs in the caller's coroutine, so it may suspend, and a piece costs no
 * allocation.
 *
 * ```
 * val end = message.readEach { boundary -> sink.write(this) }
 * ```
 *
 * A text message's pieces are cut at frame and read boundaries, not at characters (RFC 6455 §5.4): a piece may end inside one.
 */
public suspend inline fun ReceivedMessage.readEach(each: WsPiece.(Boundary) -> Unit): MessageEnd {
    while (true) {
        var step = nextPieceNow()
        if (isNotNow(step)) step = nextPieceWaiting()
        if (step is MessageEnd) return step
        val boundary = step as Boundary
        val piece = lentPiece()
        try {
            piece.each(boundary)
        } finally {
            pieceDone(boundary)
        }
        if (boundary == Boundary.End) return MessageEnd.Whole
    }
}
