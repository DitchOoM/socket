@file:OptIn(InternalIoApi::class, ExperimentalIoApi::class)

package com.ditchoom.webtransport

import com.ditchoom.buffer.ByteCount
import com.ditchoom.io.BidiStream
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ResettableSendStream
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.StoppableReceiveStream
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.transport.InternalSocketApi

/**
 * The sending half of a WebTransport stream (draft-ietf-webtrans-http3 section 4.1, 4.2): the write verbs of a
 * [com.ditchoom.io.ByteOut], [closeWrite][com.ditchoom.io.SendStream.closeWrite] for the FIN, and
 * [reset][ResettableSendStream.reset] with a [WebTransportAppErrorCode] for `RESET_STREAM`.
 *
 * A write that failed says why as a value: [com.ditchoom.outcome.End.PeerReset] with the peer's code when it sent
 * `STOP_SENDING`, the session's end when the session ended under it, [com.ditchoom.outcome.End.WeFinished] or
 * [com.ditchoom.outcome.End.WeReset] after our own [closeWrite][com.ditchoom.io.SendStream.closeWrite] or reset.
 *
 * Chrome 158 sends 255 for any reset code above it.
 */
@ExperimentalIoApi
@SubclassOptInRequired(InternalSocketApi::class)
interface WebTransportSendStream : ResettableSendStream<WebTransportAppErrorCode> {
    /**
     * Ends the sending direction after the writes made before it (the stream's FIN): the peer reads everything sent, then the end. A
     * WebTransport stream always has a FIN on the wire, so the failures are those of a write: the stream or the session [End]ed first, or the wait
     * passed.
     */
    override suspend fun closeWrite(): Outcome<Unit, TransferFailed>
}

/**
 * The receiving half of a WebTransport stream: the read verbs of a [com.ditchoom.io.ByteIn], and
 * [stop][StoppableReceiveStream.stop] with a [WebTransportAppErrorCode] for `STOP_SENDING`. Reads lend the bytes to their block:
 * valid only while it runs, `copy()` keeps them.
 *
 * A read ends with [com.ditchoom.outcome.End.PeerFinished] when the peer finished the stream,
 * [com.ditchoom.outcome.End.PeerReset] with the peer's code when it reset it, or the session's end when the session ended under it.
 * What the peer sent is reset on a browser as the browser reports it: a reset the page cannot read the code of is
 * `End.PeerReset(EndCode.None)`. Chrome 158 sends 255 for any stop code above it.
 */
@ExperimentalIoApi
@SubclassOptInRequired(InternalSocketApi::class)
interface WebTransportReceiveStream : StoppableReceiveStream<WebTransportAppErrorCode>

/**
 * A bidirectional WebTransport stream (draft section 4.2): both halves, which are also reachable as [send] and [receive]. It lives as
 * long as the block of the `acceptEach` that handed it out, or until both of its directions ended, for one this side opened.
 */
@ExperimentalIoApi
@SubclassOptInRequired(InternalSocketApi::class)
interface WebTransportStream :
    BidiStream,
    ResettableSendStream<WebTransportAppErrorCode>,
    StoppableReceiveStream<WebTransportAppErrorCode> {
    val send: WebTransportSendStream
    val receive: WebTransportReceiveStream

    override val readPolicy: Deadline get() = receive.readPolicy
    override val maxFrameBytes: ByteCount get() = receive.maxFrameBytes

    @InternalIoApi
    override val scopedReads: ScopedReads get() = receive.scopedReads
    override val writePolicy: Deadline get() = send.writePolicy

    @InternalIoApi
    override val scopedSends: ScopedSends get() = send.scopedSends

    /** Ends the sending direction after the writes made before it, as [WebTransportSendStream]'s `closeWrite` does. */
    override suspend fun closeWrite(): Outcome<Unit, TransferFailed> = send.closeWrite()

    /** Abandons the sending direction with [code], as [WebTransportSendStream.reset] does. */
    override fun reset(code: WebTransportAppErrorCode) = send.reset(code)

    /** Reads no more and asks the peer to stop sending, with [code], as [WebTransportReceiveStream.stop] does. */
    override fun stop(code: WebTransportAppErrorCode) = receive.stop(code)
}
