package com.ditchoom.webtransport

import com.ditchoom.io.ByteSink
import com.ditchoom.io.Deadline
import com.ditchoom.io.Lent
import com.ditchoom.io.Resettable
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome

/**
 * The receiving half of a WebTransport stream (draft §4.1, §4.2), read in place: [read] lends the next bytes to a block
 * and nothing is handed out to keep. Resettable: [reset] cancels the half (`STOP_SENDING`).
 *
 * The bytes are valid only while the block runs ([Lent.copy] keeps them, [Lent.retain] keeps them without a copy where the
 * stream can let them go); a use after throws [com.ditchoom.io.LentAfterScope]. On the browser backing the bytes were a
 * JavaScript `Uint8Array` and are lent from where they landed.
 */
interface WebTransportIn : Resettable {
    val isOpen: Boolean

    /** How long a [read] waits when the call names no other policy. */
    val readPolicy: Deadline

    /**
     * Waits for the next bytes, within [policy], and runs [block] on them, answering its value. The failure is the [End] the
     * stream came to ([End.PeerFinished] for a clean finish, [End.PeerReset] for a reset) or [DeadlinePassed], after which the
     * stream can be read again. Bytes [block] leaves unread are dropped.
     */
    suspend fun <R> read(
        policy: Deadline = readPolicy,
        block: Lent.() -> R,
    ): Outcome<R>
}

/**
 * [WebTransportIn.read] again and again until the stream ends, and answers how. With a bounded [policy], a wait that passes it
 * ends the loop as [DeadlinePassed] (the stream is still open then).
 */
suspend inline fun WebTransportIn.readEach(
    policy: Deadline = Deadline.UntilClosed,
    block: Lent.() -> Unit,
): Failure {
    while (true) read(policy, block).fold({ }, { return it })
}

/**
 * The sending half of a WebTransport stream: the writes of a [ByteSink] (`writeFully`, `write { }` over the stream's own memory
 * is the HTTP/3 module's), [finishWriting] to finish it, and [reset] to abort it with an application code.
 */
interface WebTransportOut :
    ByteSink,
    Resettable {
    /** Finishes the send side so the peer sees [End.PeerFinished]. Idempotent; writes after it fail. */
    suspend fun finishWriting()
}

/**
 * A bidirectional WebTransport stream (draft §4.2): [WebTransportIn] and [WebTransportOut]. [close] ends both directions: the
 * send side finishes and the receive side stops. [reset] aborts both with the code.
 */
interface WebTransportBidi :
    WebTransportIn,
    WebTransportOut {
    override val isOpen: Boolean

    /** Closes the whole stream. */
    override suspend fun close()
}
