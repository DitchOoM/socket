@file:Suppress("ktlint:standard:filename") // rule Q names the deciding file path/Paths*: what a client tells its edge.
@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Published
import com.ditchoom.io.loop.Span
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.transport.network.Spread
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.jvm.JvmInline

/** Whether a client judges its active path's silence: only one that may move on its own does. */
internal enum class Silence { Off, On }

/** What the data plane says of the active path. */
internal sealed interface PathNews {
    /** The peer was heard on the path since quiche took it, and nothing has been overdue since. */
    data object Answering : PathNews

    /** Quiche took the path and the peer was not heard on it yet: nothing is overdue, and nothing shows that it carries. */
    data object Unheard : PathNews

    /**
     * An answer to the application's data is late for the path's round trip ([SilenceThreshold.late]): worth asking another
     * network at once, and nothing else. The path keeps carrying and is not called silent.
     */
    data object Late : PathNews

    /** The path met [SilenceThreshold]: its PTO expiries, or the ack-eliciting data handed to it, went unanswered. */
    data object Silent : PathNews
}

/**
 * What a path's [PathNews.Answering] rests on. An acknowledgement of packets sent before the path stopped answering, however late it comes (a
 * queue on the way that empties), says only that the path answered then; one of a packet sent since says it answers now. The same facts
 * as a rebind's ([PathFacts.nextPacket], [PathFacts.answeredTo]) tell them apart.
 */
internal enum class Answer {
    /** The peer answered something sent since the path stopped answering, or the path never stopped. */
    Current,

    /** Something arrived, and nothing sent since the path stopped answering was acknowledged (yet). */
    Stale,
}

/**
 * Whether a path that stopped answering could be left for another network's: the peer allows it, and a spare connection id
 * is there, one more than that while the answer is only late ([Rebinds.RESERVED_IDS]).
 */
internal enum class Leave { Impossible, Possible }

/**
 * How the connection wakes its network feed: one wake pending at most, sent without waiting and without a lock. The
 * feed reads the cells it is woken for, so a wake that finds one already pending loses nothing.
 */
internal class FeedWake {
    private val channel = Channel<Unit>(1)

    /** What the feed receives from; it is woken when one is there. */
    val pending: ReceiveChannel<Unit> get() = channel

    fun poke() {
        channel.trySend(Unit)
    }
}

/**
 * The path's news, whether it could be left, and how many times it stopped answering so far, in one Long so telling allocates nothing: a silence
 * the feed missed still counts. A path late and then silent stopped once.
 */
@JvmInline
internal value class Told(
    val bits: Long,
) {
    val news: PathNews
        get() =
            when (bits and NEWS_MASK) {
                SILENT -> PathNews.Silent
                LATE -> PathNews.Late
                UNHEARD -> PathNews.Unheard
                else -> PathNews.Answering
            }

    val silences: Long get() = bits ushr NEWS_BITS

    /** What [PathNews.Answering] rests on; [Answer.Current] for any other news. */
    val answer: Answer get() = if ((bits and STALE) == 0L) Answer.Current else Answer.Stale

    /** Whether what the platform says of its network may be the sign that the path carries again: any path that does not answer in time, or not yet. */
    val hopes: HopesForNews
        get() =
            when (news) {
                is PathNews.Answering -> HopesForNews.No
                is PathNews.Unheard, is PathNews.Late, is PathNews.Silent -> HopesForNews.Yes
            }

    val leave: Leave get() = if ((bits and LEAVE) == 0L) Leave.Impossible else Leave.Possible

    /** This, told [now], and whether the path could be [leave]t. */
    fun then(
        now: PathNews,
        leave: Leave,
        answer: Answer = Answer.Current,
    ): Told {
        val could = if (leave == Leave.Possible) LEAVE else 0L
        return when (now) {
            is PathNews.Silent -> Told((stopped() shl NEWS_BITS) or could or SILENT)
            is PathNews.Late -> Told((stopped() shl NEWS_BITS) or could or LATE)
            is PathNews.Unheard -> Told((silences shl NEWS_BITS) or could or UNHEARD)
            is PathNews.Answering -> Told((silences shl NEWS_BITS) or could or (if (answer == Answer.Stale) STALE else 0L))
        }
    }

    /** The count once the path does not answer: one more, unless it did not before. */
    private fun stopped(): Long =
        when (news) {
            is PathNews.Answering, is PathNews.Unheard -> silences + 1
            is PathNews.Late, is PathNews.Silent -> silences
        }

    private companion object {
        const val SILENT = 1L
        const val LATE = 2L
        const val UNHEARD = 3L
        const val NEWS_MASK = 3L
        const val LEAVE = 4L
        const val STALE = 8L
        const val NEWS_BITS = 4
    }
}

/** Whether a word of the platform's is worth a probe of the active path. */
internal enum class HopesForNews { No, Yes }

/**
 * The edge's reading of a connection's [PathNews]: written inside the connection on each change, read on any thread,
 * and its feed woken ([wake]) to ask for a rebind each time the path is declared silent ([Told.silences]).
 */
@Published
internal class PathNewsCell(
    val wake: FeedWake = FeedWake(),
) {
    private val told = AtomicLong(0L)

    fun read(): PathNews = told().news

    fun told(): Told = Told(told.load())

    /** The feed has nothing to do for a path not heard yet, and is not woken for it: it reads that with the platform's next word. */
    fun tell(
        now: PathNews,
        leave: Leave,
        answer: Answer = Answer.Current,
    ) {
        told.store(told().then(now, leave, answer).bits)
        when (now) {
            is PathNews.Unheard -> Unit
            is PathNews.Answering, is PathNews.Late, is PathNews.Silent -> wake.poke()
        }
    }
}

/**
 * What a client's silence watch is built with: whether it judges its path ([watch]), how far its awaiting-peer probe
 * backs off ([probeCap]), where it tells the edge ([news]), how long the pauses between a client's tries are ([spread]),
 * and which network the client was opened on ([home]): another socket is had there when the one it has fails.
 */
internal class SilenceRule(
    val watch: Silence,
    val probeCap: Span,
    val news: PathNewsCell,
    val spread: Spread,
    val home: SocketPin = SocketPin.Default,
)
