package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamId

/** A [BidiStream] as the public [QuicStream]: its two directions. */
internal class CoreBidiStream(
    override val send: CoreSendStream,
    override val receive: CoreReceiveStream,
) : QuicStream,
    CoreIncoming {
    override val id: QuicStreamId get() = send.id

    /** Open while either direction is. */
    fun plainState(): PlainState =
        if (send.plainState() == PlainState.Open || receive.readState() == PlainState.Open) PlainState.Open else PlainState.Done

    /** Its block ended: an open sending direction is reset, a receiving one not read to its end is stopped. */
    fun cut() {
        send.cut()
        receive.complete()
    }

    /** The block that owned this stream returned. */
    suspend fun complete() {
        send.complete()
        receive.complete()
    }

    /** The block that owned this stream was cancelled: our direction is reset once what it wrote is acknowledged, theirs stopped now. */
    fun abandonAfterAcked(code: QuicAppErrorCode) {
        receive.stop(code)
        send.resetAfterAcked(code)
    }

    /** The block that owned this stream threw: both directions are abandoned with [code]. */
    fun abandon(code: QuicAppErrorCode) {
        receive.stop(code)
        send.reset(code)
    }
}
