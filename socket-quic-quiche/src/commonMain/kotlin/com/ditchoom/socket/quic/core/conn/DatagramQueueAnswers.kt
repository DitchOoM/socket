package com.ditchoom.socket.quic.core.conn

import com.ditchoom.socket.quic.core.life.ConnEnd

/** What [DatagramQueue.offer] did with a datagram; a closed queue answers with its [QueueLife.Closed]. */
internal sealed interface Offered {
    data object Queued : Offered

    /** Under [Overflow.RefuseNew], the queue is at its bound; nothing was queued. */
    data object Full : Offered

    /**
     * Other threads held every place for longer than an offer waits: the bound was taken by offers still being admitted
     * and none queued could be evicted in time, every slot was held, or the ring's cell was still in a taker's hands.
     * Nothing was queued; a place this offer had taken is free again.
     */
    data object Contended : Offered

    /** The connection's factory failed to make the datagram's memory with [failure]; nothing was queued or evicted. */
    class NoMemory(
        val failure: Throwable,
    ) : Offered

    /** The value's encoding needs [needed] bytes, more than its room: nothing was queued or evicted. */
    class TooLarge(
        val needed: Int,
    ) : Offered
}

/** Whether the queue takes datagrams, or was closed at the connection's close point with how it ended. */
internal sealed interface QueueLife {
    data object Open : QueueLife

    class Closed(
        val end: ConnEnd,
    ) : QueueLife,
        Offered
}

/** Whether [DatagramQueue.close] closed the queue now, or it was closed already. */
internal enum class Closing { Now, Already }

/** Whether an offer must hand the connection the queue's feed, or it is handed already. */
internal enum class Feed { Hand, Handed }

/** The ring and slots of a queue, made when its first datagram is offered. */
internal sealed interface QueueParts {
    data object Unmade : QueueParts

    class Made(
        val ring: DatagramRing,
        val slots: DatagramSlots,
    ) : QueueParts
}
