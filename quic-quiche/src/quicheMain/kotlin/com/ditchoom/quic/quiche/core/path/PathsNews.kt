@file:Suppress("ktlint:standard:filename") // rule Q names the deciding file path/Paths*: what a client tells its edge.
@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Published
import com.ditchoom.io.loop.Span
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.jvm.JvmInline

/** Whether a client judges its active path's silence: only one that may move on its own does. */
internal enum class Silence { Off, On }

/** What the data plane says of the active path. */
internal sealed interface PathNews {
    /** Something arrived since the path last went unanswered, or nothing is outstanding to be answered. */
    data object Answering : PathNews

    /**
     * An answer to the application's data is late for the path's round trip ([SilenceThreshold.late]): worth asking another
     * network at once, and nothing else. The path keeps carrying and is not called silent.
     */
    data object Late : PathNews

    /** The path met [SilenceThreshold]: its PTO expiries, or the ack-eliciting data handed to it, went unanswered. */
    data object Silent : PathNews
}

/**
 * Whether a path that stopped answering could be left for another network's: the peer allows it, and a spare connection id
 * is there, one more than that while the answer is only late ([Rebinds.RESERVED_IDS]).
 */
internal enum class Leave { Impossible, Possible }

/** Whether the peer was heard on the active path since quiche took it. One it was not heard on yet reads [PathNews.Answering], as nothing is overdue there. */
internal enum class Proven { Yes, NotYet }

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
                else -> PathNews.Answering
            }

    val silences: Long get() = bits ushr NEWS_BITS

    val proven: Proven get() = if ((bits and UNPROVEN) == 0L) Proven.Yes else Proven.NotYet

    /** Whether what the platform says of its network may be the sign that the path carries again: it is silent, or was never heard. */
    val hopes: HopesForNews get() = if (news is PathNews.Silent || proven == Proven.NotYet) HopesForNews.Yes else HopesForNews.No

    /** This, of an active path [proven] or not. */
    fun provenAs(proven: Proven): Told =
        when (proven) {
            Proven.Yes -> Told(bits and UNPROVEN.inv())
            Proven.NotYet -> Told(bits or UNPROVEN)
        }

    val leave: Leave get() = if ((bits and LEAVE) == 0L) Leave.Impossible else Leave.Possible

    /** This, told [now], and whether the path could be [leave]t. */
    fun then(
        now: PathNews,
        leave: Leave,
    ): Told {
        val could = (if (leave == Leave.Possible) LEAVE else 0L) or (bits and UNPROVEN)
        return when (now) {
            is PathNews.Silent -> Told((stopped() shl NEWS_BITS) or could or SILENT)
            is PathNews.Late -> Told((stopped() shl NEWS_BITS) or could or LATE)
            is PathNews.Answering -> Told((silences shl NEWS_BITS) or could)
        }
    }

    /** The count once the path does not answer: one more, unless it did not before. */
    private fun stopped(): Long = if ((bits and NEWS_MASK) == 0L) silences + 1 else silences

    private companion object {
        const val SILENT = 1L
        const val LATE = 2L
        const val NEWS_MASK = 3L
        const val LEAVE = 4L
        const val UNPROVEN = 8L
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

    fun tell(
        now: PathNews,
        leave: Leave,
    ) {
        told.store(told().then(now, leave).bits)
        wake.poke()
    }

    /** The active path is [proven] or not yet: read with the platform's next word, and no reason to wake the feed. */
    fun tell(proven: Proven) = told.store(told().provenAs(proven).bits)
}

/**
 * What a client's silence watch is built with: whether it judges its path ([watch]), how far its awaiting-peer probe
 * backs off ([probeCap], the idle timeout), and where it tells the edge ([news]).
 */
internal class SilenceRule(
    val watch: Silence,
    val probeCap: Span,
    val news: PathNewsCell,
)
