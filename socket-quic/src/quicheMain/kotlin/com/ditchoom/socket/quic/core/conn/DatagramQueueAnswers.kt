package com.ditchoom.socket.quic.core.conn

import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.observe.OpKind
import com.ditchoom.socket.quic.core.observe.OpOutcome
import com.ditchoom.socket.quic.core.observe.OpPlace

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

/**
 * Who hears the length of each datagram an offer to a [DatagramQueue] queued, on the offering thread, once the offer
 * left the queue and before it answers [Offered.Queued]: a length known only once a value is encoded leaves the queue
 * here, with no object made for it.
 */
internal sealed interface Queuing {
    /** Nobody: an offer whose length is not recorded. */
    data object Unheard : Queuing

    /** [conn]'s operation trail records the send with its length, and [conn] is handed the queue's feed if it must be. */
    class Recorded(
        val conn: Conn,
    ) : Queuing
}

/** [queue] queued a datagram of [length] bytes: told to whoever hears it. */
internal fun Queuing.queued(
    queue: DatagramQueue,
    length: Int,
) = when (this) {
    is Queuing.Unheard -> Unit
    is Queuing.Recorded -> {
        val mark = conn.ops.mark(OpKind.DatagramSend)
        conn.ops.submitted(mark, 0L) {
            if (queue.wantsFeed() == Feed.Hand) conn.placed(queue.feedWork, CallerPlace.HandToLoop) else OpPlace.Queued
        }
        conn.ops.completed(mark, 0L, OpOutcome.Sent, length.toLong())
    }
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
