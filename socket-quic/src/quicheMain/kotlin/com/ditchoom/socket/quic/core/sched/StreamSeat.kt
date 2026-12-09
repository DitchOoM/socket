@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.sched

import com.ditchoom.socket.quic.core.observe.Queue
import com.ditchoom.socket.quic.core.observe.StreamSide
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext
import kotlin.jvm.JvmInline

/**
 * A stream seat's word: the side its steps go to now, the side its steer wants, and how many of its steps are queued or
 * running. The side changes only when none is, so a stream's steps never overlap and keep their order across a move.
 */
@JvmInline
internal value class SeatWord(
    val packed: Long,
) {
    val queued: Long get() = packed ushr 2
    val side: StreamSide get() = if (packed and SIDE == 0L) StreamSide.Loop else StreamSide.Workers
    val wanted: StreamSide get() = if (packed and WANTED == 0L) StreamSide.Loop else StreamSide.Workers

    /** One more step, queued on [side], the side wanted from now if none was queued, else the side now. */
    fun queuedOne(): SeatWord {
        val to = if (queued == 0L) wanted else side
        return SeatWord(((queued + 1) shl 2) or bitOf(to, SIDE) or (packed and WANTED))
    }

    fun wanting(to: StreamSide): SeatWord = SeatWord((packed and WANTED.inv()) or bitOf(to, WANTED))

    companion object {
        private const val SIDE = 1L
        private const val WANTED = 2L

        private fun bitOf(
            side: StreamSide,
            bit: Long,
        ): Long = if (side == StreamSide.Loop) 0L else bit

        fun at(side: StreamSide): SeatWord = SeatWord(bitOf(side, SIDE) or bitOf(side, WANTED))
    }
}

/**
 * One stream handler's dispatcher, for a handler the library places: each step goes to its connection's loop lane or to
 * its workers lane, as the stream's [StreamSteer] wants. A stream moves only while none of its steps is queued or
 * running, so its steps run one at a time and in order on either side; a move costs the one handoff any step to the
 * other side costs. A handler that runs in a dispatcher of its own (`withContext`) is pinned there: those steps are not
 * this seat's.
 */
@Queue
internal class StreamSeat(
    /** The connection's loop lane. */
    private val loop: CoroutineDispatcher,
    /** The stream's connection's lane on its endpoint's workers. */
    private val workers: CoroutineDispatcher,
    start: StreamSide,
    /** Where the stream's steps should run, told of each, on the thread that ran it. */
    private val steer: Steer,
    /** Told of each step that held its thread past its pool's bound. */
    private val report: SeatReport = SeatReport.None,
) : CoroutineDispatcher() {
    private val word = AtomicLong(SeatWord.at(start).packed)

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        while (true) {
            val now = SeatWord(word.load())
            val next = now.queuedOne()
            if (word.compareAndSet(now.packed, next.packed)) {
                return when (next.side) {
                    StreamSide.Loop -> loop.dispatch(context, block)
                    StreamSide.Workers -> workers.dispatch(context, block)
                }
            }
        }
    }

    /**
     * The thread that ran one of this seat's steps, after it returned, which took [nanos]. The steer may want the other
     * side; the stream goes there at its next step that finds none queued.
     */
    fun stepped(
        nanos: Long,
        /** Its pool's stall bound: a step this long is reported held. */
        boundNanos: Long,
    ) {
        if (nanos >= boundNanos) report.held(SeatWord(word.load()).side, nanos)
        val want = steer.stepped(nanos)
        // Wanted before the count falls: the step that next finds none queued goes where the steer wants.
        want(want)
        // The queued count is the word's high bits: one step less is four less.
        word.addAndFetch(-QUEUED_ONE)
    }

    /** The thread that ran a step that was not dispatched here, the handler's first, inside its acceptor's: it took [nanos]. */
    fun firstStepped(nanos: Long) = want(steer.stepped(nanos))

    /** Any thread: the side the next step goes to if none is queued then. */
    fun wanted(): StreamSide = SeatWord(word.load()).wanted

    /** Any thread: the side steps go to now. */
    fun side(): StreamSide = SeatWord(word.load()).side

    private fun want(side: StreamSide) {
        while (true) {
            val now = SeatWord(word.load())
            if (now.wanted == side || word.compareAndSet(now.packed, now.wanting(side).packed)) return
        }
    }

    override fun toString(): String = "StreamSeat(${side()})"

    private companion object {
        const val QUEUED_ONE = 4L
    }
}

/** What a stream's seat tells of its handler, on the thread of the step it tells of: the connection's trail records it. */
internal interface SeatReport {
    /** The stream's next steps go [to] its loop or its workers. */
    fun moved(to: StreamSide)

    /** A step of the stream held its thread, [on] its loop or its workers, for [nanos]. */
    fun held(
        on: StreamSide,
        nanos: Long,
    )

    /** Tells nobody. */
    object None : SeatReport {
        override fun moved(to: StreamSide) = Unit

        override fun held(
            on: StreamSide,
            nanos: Long,
        ) = Unit
    }
}

/** Where a stream's steps should run: told of each step as it returns, never of two at once. */
internal fun interface Steer {
    /** A step of [nanos] ran: the side the stream's next steps should run on. */
    fun stepped(nanos: Long): StreamSide
}
