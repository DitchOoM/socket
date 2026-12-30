package com.ditchoom.quic.quiche.core.stream

import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.quiche.core.life.ConnEnd

/** What a stream's reader waits for, which decides whether a client speaks up on a path gone quiet. */
internal enum class Awaits {
    /** A read is pending: the peer owes what it asked for. */
    Reply,

    /** No read is pending: the reader only holds the stream's memory, or its consumer wants nothing now. */
    Nothing,
}

/** What a parked operation says when the table retries it. */
internal enum class Retry {
    /** It finished: resumed its caller, or found its caller gone. */
    Settled,

    /** Still waiting. */
    Again,

    /** Nobody waits. It stays only for the connection's end, or for what comes next, to find what it holds. */
    Held,
}

/** A parked operation the [StreamTable] resumes. Runs inside the connection. */
internal interface Waiter {
    fun retry(table: StreamTable): Retry

    /** The connection ended with the operation still parked. */
    fun connectionEnded(end: ConnEnd)

    /** The peer asked for no more, with [code], while the operation was not parked and its queue still held memory. */
    fun stoppedByPeer(code: QuicAppErrorCode) = Unit

    /** We reset the stream's sending side while the operation was not parked and its queue still held memory. */
    fun resetByUs() = Unit

    /** Whose the bytes are that the connection's end finds unread: see [HeldFor]. */
    val heldFor: HeldFor get() = HeldFor.Reads

    /** Inside: it is the stream's reader no more. */
    fun left() = Unit

    /**
     * Whether a read waits for bytes: parked, and nothing it was handed is still to be taken. A reader that is only the stream's
     * place-holder (no read out, or one answered and not yet taken) has not looked at what the stream holds.
     */
    fun waitsForBytes(): Boolean = true

    /** Whether [turn] parked it: a turn that leaves takes every one of its own with it. */
    fun isOf(turn: StreamTurn): Boolean = false

    /** The bytes a write accepted that quiche has not taken: a send queue's, nothing else has any. */
    fun accepted(): Long = 0L
}

/** Whom the end of a connection holds a stream's unread bytes for. */
internal enum class HeldFor {
    /** Reads that may come or not: the caller's close of the ended connection lets the bytes go. */
    Reads,

    /** The stream's receiver, which is called with them and then with the end, whatever the caller does with the connection meanwhile. */
    Receiver,
}

/** Whether a read's caller still has to take bytes it was handed. */
internal enum class InHand { Yes, No }

/** The slot of a stream that nothing waits on. */
internal object Nobody : Waiter {
    override fun retry(table: StreamTable): Retry = Retry.Settled

    override fun connectionEnded(end: ConnEnd) = Unit
}
