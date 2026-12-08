package com.ditchoom.socket.http3

import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.socket.http3.codec.Http3ErrorCode
import com.ditchoom.socket.http3.codec.Http3FrameType
import com.ditchoom.socket.http3.codec.VarIntCodec
import com.ditchoom.socket.http3.codec.WebTransportWire
import com.ditchoom.socket.quic.Gone
import com.ditchoom.socket.quic.NeverThis
import com.ditchoom.socket.quic.NotNow
import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.SendEnd
import com.ditchoom.socket.quic.StreamWrite

/** What a control capsule's write came to. */
internal sealed interface WireWrite {
    /** QUIC took it whole. */
    data object Taken : WireWrite

    /** QUIC refused it; the session ends as [end] says. */
    data class Refused(
        val end: WebTransportSessionEnd,
    ) : WireWrite
}

/**
 * A session's CONNECT stream as its owner writes it: each capsule in one HTTP/3 DATA frame, in one pooled buffer, freed
 * once QUIC has taken it. Only the owner coroutine calls this, so its writes need no lock.
 */
internal class ControlWire(
    private val connect: RawStream.Both,
    private val pool: BufferPool,
    private val policy: WritePolicy,
) {
    /** Writes WT_DRAIN_SESSION. */
    suspend fun drain(): WireWrite {
        val frame = dataFrame(WebTransportWire.drainSessionCapsuleSize()) { WebTransportWire.writeDrainSessionCapsule(it) }
        val written =
            try {
                connect.send.seam.write(frame, policy = policy)
            } finally {
                frame.freeIfNeeded()
            }
        return when (written) {
            StreamWrite.Written -> WireWrite.Taken
            is StreamWrite.NotWritten -> WireWrite.Refused(endOf(written))
        }
    }

    /**
     * Puts on the wire what [end] asks of the CONNECT stream (draft-17 §6), and answers what a local close came to:
     * WT_CLOSE_SESSION and the FIN at once for a local close; the FIN for a peer's close; a reset in both directions for
     * an abort or a violation; nothing once the connection has ended.
     */
    suspend fun afterEnd(end: WebTransportSessionEnd): WebTransportCloseOutcome =
        when (end) {
            is WebTransportSessionEnd.ByLocal -> {
                val written = closeAndFinish(end.close)
                connect.receive.stop(QuicAppErrorCode(WebTransportWire.WT_SESSION_GONE))
                when (written) {
                    StreamWrite.Written -> WebTransportCloseOutcome.Closed
                    is StreamWrite.NotWritten -> WebTransportCloseOutcome.ClosedUnsent(CloseUnsent.Refused(written))
                }
            }
            is WebTransportSessionEnd.ByPeer -> {
                connect.send.seam.writeEnd()
                connect.receive.stop(QuicAppErrorCode(WebTransportWire.WT_SESSION_GONE))
                WebTransportCloseOutcome.EndedFirst(end)
            }
            is WebTransportSessionEnd.AbortedByPeer, is WebTransportSessionEnd.AbortedByLocal,
            is WebTransportSessionEnd.PeerViolated, is WebTransportSessionEnd.ConnectionEnded,
            -> {
                abandon(end)
                WebTransportCloseOutcome.EndedFirst(end)
            }
        }

    /** Resets both directions as [end] says, without suspending: an abort, a violation, or a cancelled owner. */
    fun abandon(end: WebTransportSessionEnd) {
        val code =
            when (end) {
                is WebTransportSessionEnd.ConnectionEnded -> return
                is WebTransportSessionEnd.PeerViolated -> end.violation.resetCode()
                is WebTransportSessionEnd.AbortedByLocal ->
                    when (end.why) {
                        is WebTransportAbort.HandlerFailed, WebTransportAbort.ControlStreamBusy, is WebTransportAbort.CapsuleTooLarge ->
                            Http3ErrorCode.INTERNAL_ERROR
                        WebTransportAbort.Cancelled, is WebTransportAbort.WriteDeadlinePassed -> Http3ErrorCode.REQUEST_CANCELLED
                    }
                is WebTransportSessionEnd.AbortedByPeer, is WebTransportSessionEnd.ByPeer -> WebTransportWire.WT_SESSION_GONE
                // A close that could not be written: the peer learns the session is gone from the reset.
                is WebTransportSessionEnd.ByLocal -> Http3ErrorCode.REQUEST_CANCELLED
            }
        connect.send.reset(QuicAppErrorCode(code))
        connect.receive.stop(QuicAppErrorCode(code))
    }

    private suspend fun closeAndFinish(close: WebTransportClose): StreamWrite {
        val frame =
            dataFrame(WebTransportWire.closeSessionCapsuleSize(close.reasonBytes)) {
                WebTransportWire.writeCloseSessionCapsule(it, close.code.toInt(), close.reason, close.reasonBytes)
            }
        return try {
            connect.send.seam.write(frame, SendEnd.Finish, policy)
        } finally {
            frame.freeIfNeeded()
        }
    }

    private inline fun dataFrame(
        capsuleBytes: Int,
        capsule: (WriteBuffer) -> Unit,
    ) = pool
        .allocate(
            VarIntCodec.encodedLength(Http3FrameType.DATA) + VarIntCodec.encodedLength(capsuleBytes.toLong()) + capsuleBytes,
        ).also { frame ->
            VarIntCodec.encode(frame, Http3FrameType.DATA, EncodeContext.Empty)
            VarIntCodec.encode(frame, capsuleBytes.toLong(), EncodeContext.Empty)
            capsule(frame)
            frame.resetForRead()
        }

    private fun endOf(refused: StreamWrite.NotWritten): WebTransportSessionEnd =
        when (refused) {
            // Our FIN already went: this side closed the session cleanly.
            Gone.Finished -> WebTransportSessionEnd.ByLocal(WebTransportClose.Clean)
            // The capsule did not go, and the stream is left as it was: the session cannot say what it meant to.
            NotNow.SenderBusy -> WebTransportSessionEnd.AbortedByLocal(WebTransportAbort.ControlStreamBusy)
            is NeverThis.TooLarge ->
                WebTransportSessionEnd.AbortedByLocal(WebTransportAbort.CapsuleTooLarge(refused.neededBytes, refused.maxBytes))
            is Gone.PeerStopped -> WebTransportSessionEnd.AbortedByPeer(refused.code)
            is Gone.ConnectionEnded -> WebTransportSessionEnd.ConnectionEnded(refused.end)
            is Gone.DeadlinePassed ->
                WebTransportSessionEnd.AbortedByLocal(WebTransportAbort.WriteDeadlinePassed(refused.bytesTaken))
        }
}
