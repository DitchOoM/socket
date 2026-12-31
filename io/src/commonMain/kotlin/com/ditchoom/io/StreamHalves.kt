@file:MustUseReturnValues

package com.ditchoom.io

import com.ditchoom.outcome.CloseWriteFailed
import com.ditchoom.outcome.Outcome

/**
 * The sending half of one stream of ordered bytes. The verbs are [ByteOut]'s ([write], [queue] and [flush], from any
 * number of coroutines, each call's bytes whole).
 *
 * Write ownership: the caller's buffer is borrowed for the call and never freed by the stream; the caller frees it, and
 * its position has moved past what was sent. A stream that queues instead of transmitting copies.
 *
 * What ends the half, as a write answers it: [closeWrite] is `End.WeFinished`; a peer that asked us to stop is
 * `End.PeerReset(code)` (only where the carrier has a stop, see [StoppableReceiveStream]); our own reset is `End.WeReset`.
 */
@ExperimentalIoApi
@SubclassOptInRequired(InternalIoApi::class)
interface SendStream : ByteOut {
    /**
     * Ends our direction after everything written and [queued][queue]: the peer reads to the end of it and then `End.PeerFinished` (a FIN), while
     * reads of this stream's receive half, where it has one, go on. Idempotent; a stream already ended another way answers
     * the failure it ended with.
     *
     * The peer never reads this end after a part of a message, a message being what one write call was given ([ByteOut]). The finish
     * waits for the writes made before it, each under its own deadline; a finish that is cancelled while it waits ends nothing and
     * touches nobody's write. Behind a write that was cut (cancelled, or its deadline passed, with a part of it sent) there is no finish:
     * the peer reads a reset, or the connection's end where the carrier has no reset, and this answers that end.
     *
     * Success is that our end was handed over, not that the peer has it: over TLS the goodbye (close_notify) went to the transport, and
     * what the peer reads of it, or whether it reads before it resets, is its own. Nothing is waited for from the peer.
     */
    suspend fun closeWrite(): Outcome<Unit, CloseWriteFailed>
}

/**
 * A [SendStream] of a carrier that can abandon one stream without the others: QUIC, WebTransport, data channels.
 * TCP and HTTP/2 are not (a TCP reset and an HTTP/2 RST_STREAM, RFC 9113 sections 5.1 and 6.4, end both directions), so their
 * halves have no `reset` to call; an HTTP/2 stream's `reset` lives on the stream, with its own code type.
 */
@ExperimentalIoApi
@SubclassOptInRequired(InternalIoApi::class)
interface ResettableSendStream<in C : StreamCode> : SendStream {
    /**
     * Abandons our direction with [code]: unsent bytes are dropped, the peer's reads of it end `End.PeerReset(code.end)` once
     * the reset reaches it (bytes that arrived before it may be read first, never bytes sent after it), and our writes fail `End.WeReset`. Never suspends. Idempotent: the first end of the half wins. The other
     * direction, where the stream has one, is not touched.
     */
    fun reset(code: C)
}

/**
 * The receiving half of one stream of ordered bytes. The read verbs are [ByteIn]'s ([read] and [readEach], with a
 * decoder or without), scoped: what a block is lent is valid only while it runs.
 *
 * What ends the half, as a read answers it: the peer's [SendStream.closeWrite] is `End.PeerFinished` after every byte it
 * sent; the peer's reset is `End.PeerReset(code)`, after at most the bytes that reached us before it and never with bytes sent after it.
 */
@ExperimentalIoApi
@SubclassOptInRequired(InternalIoApi::class)
interface ReceiveStream : ByteIn

/**
 * A [ReceiveStream] of a carrier that can ask the peer to stop sending on one stream: QUIC and WebTransport only (HTTP/2 and
 * TCP have no such thing, and `stop` is not an alias for a reset there).
 */
@ExperimentalIoApi
@SubclassOptInRequired(InternalIoApi::class)
interface StoppableReceiveStream<in C : StreamCode> : ReceiveStream {
    /**
     * Asks the peer to stop sending, with [code]: the peer's writes fail `End.PeerReset(code.end)` once the stop reaches it, and our reads fail
     * `End.WeClosed(code.end)` from now on. Never suspends. Idempotent, and a no-op once the peer's direction already ended.
     * Our send half, where the stream has one, is not touched.
     */
    fun stop(code: C)
}

/**
 * A send half and a receive half of the same stream. What each half can do beyond the plain verbs is the carrier's own:
 * a QUIC stream is also `ResettableSendStream<QuicAppErrorCode>` and `StoppableReceiveStream<QuicAppErrorCode>`; a TCP
 * connection is only this.
 */
@ExperimentalIoApi
@SubclassOptInRequired(InternalIoApi::class)
interface BidiStream :
    SendStream,
    ReceiveStream
