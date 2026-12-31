package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3FrameType
import com.ditchoom.http.h3.VarIntCodec
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.BusyKind
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.TooLarge
import com.ditchoom.quic.Gone
import com.ditchoom.quic.NeverThis
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite

/** What a control capsule's write came to. */
internal sealed interface WireWrite {
    /** QUIC took it whole. */
    data object Taken : WireWrite

    /** QUIC refused it; the session ends as [over] says. */
    class Refused(
        val over: SessionOver,
    ) : WireWrite
}

/**
 * A session's CONNECT stream as its owner writes it: each capsule in one HTTP/3 DATA frame, in one pooled buffer, freed
 * once QUIC has taken it. Only the owner coroutine calls this, so its writes need no lock.
 */
internal class ControlWire(
    private val connect: RawStream.Both,
    private val pool: BufferPool,
    private val policy: Deadline,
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
     * Puts on the wire what the session's end [owes] the CONNECT stream (draft-17 §6): WT_CLOSE_SESSION and the FIN at once for a close of
     * this side; the FIN for a peer's close; a reset in both directions for a cut or a broken rule; nothing once the connection has ended.
     * A close QUIC refuses is not told: the session is over by this side's close, and the peer learns it from the stream's own end. One that QUIC
     * has not taken within [wait] is left with it, and goes when the peer has room for it.
     */
    suspend fun afterEnd(
        owes: ConnectOwes,
        wait: Deadline,
    ) {
        when (owes) {
            is ConnectOwes.Close -> {
                closeAndFinish(owes, wait)
                connect.receive.stop(QuicAppErrorCode(WebTransportWire.WT_SESSION_GONE))
            }
            ConnectOwes.Finish -> {
                connect.send.seam.writeEnd(wait)
                connect.receive.stop(QuicAppErrorCode(WebTransportWire.WT_SESSION_GONE))
            }
            is ConnectOwes.Reset, ConnectOwes.Nothing -> abandon(owes)
        }
    }

    /** Resets both directions as what the end [owes] says, without suspending: a cut, a broken rule, or a cancelled owner. */
    fun abandon(owes: ConnectOwes) {
        val code =
            when (owes) {
                ConnectOwes.Nothing -> return
                is ConnectOwes.Reset -> owes.code
                ConnectOwes.Finish -> WebTransportWire.WT_SESSION_GONE
                // A close that could not be written: the peer learns the session is gone from the reset.
                is ConnectOwes.Close -> Http3ErrorCode.REQUEST_CANCELLED
            }
        connect.send.reset(QuicAppErrorCode(code))
        connect.receive.stop(QuicAppErrorCode(code))
    }

    private suspend fun closeAndFinish(
        close: ConnectOwes.Close,
        wait: Deadline,
    ) {
        val reasonBytes = Utf8.Lenient.size(close.reason).toInt()
        val frame =
            dataFrame(WebTransportWire.closeSessionCapsuleSize(reasonBytes)) {
                WebTransportWire.writeCloseSessionCapsule(it, close.code.toInt(), close.reason, reasonBytes)
            }
        try {
            connect.send.seam.write(frame, SendEnd.Finish, wait)
        } finally {
            frame.freeIfNeeded()
        }
    }

    private inline fun dataFrame(
        capsuleBytes: Int,
        capsule: (WriteBuffer) -> Unit,
    ) = pool
        .allocate(
            (VarIntCodec.encodedLength(Http3FrameType.DATA) + VarIntCodec.encodedLength(capsuleBytes.toLong()) + capsuleBytes).bytes,
        ).also { frame ->
            VarIntCodec.encode(frame, Http3FrameType.DATA, EncodeContext.Empty)
            VarIntCodec.encode(frame, capsuleBytes.toLong(), EncodeContext.Empty)
            capsule(frame)
            frame.resetForRead()
        }

    private fun endOf(refused: StreamWrite.NotWritten): SessionOver =
        when (refused) {
            // Our FIN already went: this side closed the session cleanly.
            Gone.Finished -> SessionOver.WeClosedClean
            // The capsule did not go, and the stream is left as it was: the session cannot say what it meant to.
            NotNow.SenderBusy -> SessionOver.notWritten(Http3ErrorCode.INTERNAL_ERROR, Busy(BusyKind.Sender))
            is NeverThis.TooLarge ->
                SessionOver.notWritten(
                    Http3ErrorCode.INTERNAL_ERROR,
                    TooLarge(refused.neededBytes.inWholeBytes, refused.maxBytes.inWholeBytes),
                )
            is Gone.PeerStopped -> SessionOver.peerReset(refused.code)
            is Gone.ConnectionEnded -> SessionOver.connectionEnded(refused.end)
            is Gone.DeadlinePassed -> SessionOver.notWritten(Http3ErrorCode.REQUEST_CANCELLED, DeadlinePassed(refused.bytesTaken))
        }
}
