package com.ditchoom.quic

import com.ditchoom.buffer.ByteCount
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Value

// Why a send did not go, grouped by what the caller does next. One declaration per reason, shared by every send that can
// answer it ([StreamWrite.NotWritten], [StreamSend.NotSent], [DatagramSend.NotSent]), so a `when` branches on a group
// (`is Gone`) or on a case (`Gone.Finished`). Objects stay singletons, and a group allocates nothing.

/** Stop sending: nothing more goes this way, ever. */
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
    ) : Over,
        DatagramSend.NotSent {
        /** This as the verbs answer it, made once. */
        @InternalQuicApi val failure: End = end.asEnd()

        override fun toString(): String = "ConnectionEnded($end)"
    }

    /**
     * The write's deadline passed after the QUIC stack took [bytesTaken] bytes of it. The direction was reset, so the
     * peer never reads the part as the whole. Later writes answer the same; a try-send answers [Finished].
     */
    @Value
    class DeadlinePassed(
        val bytesTaken: Long,
    ) : Gone,
        StreamWrite.NotWritten {
        override fun toString(): String = "DeadlinePassed($bytesTaken)"
    }

    /** Datagrams are off on this endpoint, or the peer did not advertise them: no datagram goes on this connection. */
    data object NotNegotiated : Gone, DatagramSend.NotSent
}

/** Wait or retry: nothing was taken, and the direction goes on. */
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

    /**
     * The datagram send queue had no place for the datagram: wait with [awaitRoom] and send again, or drop the datagram.
     * One per channel.
     *
     * Under [DatagramOverflow.RefuseNew] the queue is at its high-water mark. Under [DatagramOverflow.EvictOldest] a
     * send from one thread at a time is never refused; with sends from several threads at once it is refused only
     * when other threads held what it needed for longer than a send waits: every place in the queue taken by sends
     * still copying their datagrams, with none queued to evict; more sends copying at once than the engine keeps
     * spare memory slots for (64); or the queue's next cell still being emptied by the connection.
     */
    @Value
    class QueueFull(
        private val room: DatagramRoomWait,
    ) : NotNow,
        DatagramSend.NotSent {
        /**
         * Suspends until the send queue has drained to its low-water mark, or the channel became unavailable; callers
         * waiting together are woken in the order they began to wait. Returns at once, allocating nothing, when the
         * queue is already that low.
         */
        suspend fun awaitRoom() = room.awaitRoom()
    }
}

/** Never this value as it is: change it (split it), then send again. The direction goes on. */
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
        StreamSend.NotSent,
        DatagramSend.NotSent
}
