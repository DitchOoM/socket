package com.ditchoom.quic

import com.ditchoom.buffer.ByteCount
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Value

// Why a send did not go, grouped by what the caller does next. One declaration per reason, shared by every send that can
// answer it ([StreamWrite.NotWritten], [StreamSend.NotSent]), so a `when` branches on a group
// (`is Gone`) or on a case (`Gone.Finished`). Objects stay singletons, and a group allocates nothing.

/** Stop sending: nothing more goes this way, ever. */
@InternalQuicApi
sealed interface Gone {
    /** The direction is over: every later send on it answers the same, and [NotNow.WindowFull.awaitRoom] wakes to it. */
    sealed interface Over :
        Gone,
        StreamRoom,
        StreamWrite.NotWritten,
        StreamSend.NotSent

    /**
     * This side already ended the direction, by [QuicSendStream.finish], a send with [SendEnd.Finish] or
     * [QuicSendStream.reset]: nothing was queued.
     */
    data object Finished : Over

    /** The peer asked this side to stop sending, with [code] (STOP_SENDING). */
    @Value
    class PeerStopped(
        val code: QuicAppErrorCode,
    ) : Over {
        /** This as the verbs answer it, made once. */
        @InternalQuicApi val failure: End = End.PeerReset(code)

        override fun toString(): String = "PeerStopped($code)"
    }

    /** The connection ended, or passed its close point, with [end]. */
    @Value
    class ConnectionEnded(
        val end: QuicConnectionEnd,
    ) : Over {
        /** This as the verbs answer it, made once. */
        @InternalQuicApi val failure: End = end.asEnd()

        override fun toString(): String = "ConnectionEnded($end)"
    }

    /**
     * The write's deadline passed after the QUIC stack took [bytesTaken] bytes of it. With some
     * taken the direction was reset, so the peer never reads the part as the whole; later writes answer the same, and a try-send
     * answers [Finished]. With none nothing of the message went, and the stream goes on.
     */
    @Value
    class DeadlinePassed(
        val bytesTaken: Long,
    ) : Gone,
        StreamWrite.NotWritten {
        override fun toString(): String = "DeadlinePassed($bytesTaken)"
    }
}

/** Wait or retry: nothing was taken, and the direction goes on. */
@InternalQuicApi
sealed interface NotNow {
    /**
     * Another call sends on this stream: a stream has one sender at a time. Nothing was taken, the bytes did not move,
     * and the direction and the other call go on as they were.
     */
    data object SenderBusy : NotNow, StreamWrite.NotWritten, StreamSend.NotSent

    /**
     * The stream's send queue had no room for all of the value: nothing was taken. Wait with [awaitRoom] and send it
     * again, or stop. The queue empties as the peer's flow control and the congestion window let the connection send.
     * One per stream.
     */
    @Value
    class WindowFull(
        private val room: StreamRoomWait,
    ) : NotNow,
        StreamSend.NotSent {
        /**
         * Suspends until the send queue has room again, the direction is over, or [policy]'s deadline passes. A passed
         * deadline leaves the direction open: what was queued still goes. The wait holds the stream's sender; made while
         * another call holds it, it answers [StreamRoom.Room] at once and the send made next answers [SenderBusy].
         */
        suspend fun awaitRoom(policy: Deadline = Deadline.UntilClosed): StreamRoom = room.awaitRoom(policy)
    }
}

/** Never this value as it is: change it (split it), then send again. The direction goes on. */
@InternalQuicApi
sealed interface NeverThis {
    /**
     * The value can never go as one: its encoding needs [neededBytes], more than the [maxBytes] one value (a stream's
     * value, or one datagram's payload now) carries. Nothing was taken.
     */
    @Value
    class TooLarge(
        val neededBytes: ByteCount,
        val maxBytes: ByteCount,
    ) : NeverThis,
        StreamWrite.NotWritten,
        StreamSend.NotSent
}
