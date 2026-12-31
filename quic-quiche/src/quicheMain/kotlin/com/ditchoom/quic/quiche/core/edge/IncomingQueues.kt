package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.News
import com.ditchoom.io.Unclaimed
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.loop.Published
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.stream.StreamKind
import com.ditchoom.quic.quiche.core.stream.kindOf
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The streams the peer opened that nobody accepted yet, oldest first, in a queue per kind: an acceptor of one kind
 * never takes, or waits behind, a stream of the other. An acceptor that is cancelled leaves its stream here.
 */
@OptIn(ExperimentalAtomicApi::class)
@Published
internal class IncomingQueues {
    val bidirectional = Unclaimed<PeerStream>()
    val unidirectional = Unclaimed<PeerStream>()

    private val count = AtomicLong(0L)

    /** How many streams of either kind were offered. */
    val offered: Long get() = count.load()

    /** Told after each offer, so an acceptor of either kind waits for one word, not a select over two. */
    internal val arrived = News()

    /** The takes of [receiveAny], which finds a stream without waiting as [Unclaimed.next] does and gives a turn as it does. */
    internal val inARow = InlineRun()

    /** Inside: the peer opened the stream [peer] names. One that comes after the end has nobody to accept it, and ends with its connection. */
    fun offer(peer: PeerStream) {
        count.addAndFetch(1L).let { }
        when (kindOf(QuicStreamId(peer.id))) {
            StreamKind.Bidirectional -> bidirectional.offer(peer)
            StreamKind.Unidirectional -> unidirectional.offer(peer)
        }
        arrived.tell()
    }

    /**
     * The next stream of either kind, whichever is there first. Inline, so the acceptor parks in its own suspend frame:
     * the wait then reuses the parked continuation it made for the acceptor's last one.
     */
    suspend inline fun receiveAny(): PeerStream {
        currentCoroutineContext().ensureActive()
        if (inARow.turnDue()) inARow.giveTurn()
        while (true) {
            bidirectional.poll({ return passedOn(it) }, { })
            unidirectional.poll({ return passedOn(it) }, { })
            if (bidirectional.isOver && unidirectional.isOver) {
                arrived.tell()
                return bidirectional.take()
            }
            // A stream offered after the two looks was told of after them, so this does not miss it.
            arrived.await()
        }
    }

    /** [taken], and word for an acceptor of either kind that waits beside this one, if there is more to have or the end to hear. */
    internal fun passedOn(taken: PeerStream): PeerStream {
        if (bidirectional.isReady || unidirectional.isReady) arrived.tell()
        return taken
    }

    /** The next stream of the kinds [handled] names: of one kind, that kind's queue; of both, whichever is there first. Inline, as [receiveAny] is. */
    suspend inline fun receive(handled: Handled): PeerStream =
        when (handled) {
            Handled.Bidirectional -> bidirectional.take()
            Handled.Unidirectional -> unidirectional.take()
            Handled.Both -> receiveAny()
        }

    /** The connection ended: a parked accept and every later one fail with [cause], once what arrived before was accepted. */
    fun close(cause: Throwable) {
        bidirectional.close(cause)
        unidirectional.close(cause)
        arrived.tell()
    }
}
