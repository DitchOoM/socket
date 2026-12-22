@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.io.loop.Queue
import com.ditchoom.quic.quiche.core.observe.MoveWhy
import com.ditchoom.quic.quiche.core.observe.StreamSide
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext
import kotlin.jvm.JvmInline

/**
 * A stream seat's word: the side its steps go to now, and how many were dispatched. Only dispatches add to it; a move
 * changes the side, and only while every step dispatched has ended, so a stream's steps never overlap and keep their order
 * across a move.
 */
@JvmInline
internal value class SeatWord(
    val packed: Long,
) {
    val dispatched: Long get() = packed ushr 1
    val side: StreamSide get() = if (packed and SIDE == 0L) StreamSide.Loop else StreamSide.Workers

    fun on(to: StreamSide): SeatWord = SeatWord((packed and SIDE.inv()) or bitOf(to))

    companion object {
        private const val SIDE = 1L

        /** One more step dispatched: the count is the word's high bits. */
        const val DISPATCHED_ONE = 2L

        private fun bitOf(side: StreamSide): Long = if (side == StreamSide.Loop) 0L else SIDE

        fun at(side: StreamSide): SeatWord = SeatWord(bitOf(side))
    }
}

/**
 * The dispatcher of one stream's handler: each step goes to its connection's [loop] lane or its lane on the [workers],
 * the side its [steer] wants, which it moves to at the end of a step that leaves none dispatched and not yet ended.
 *
 * Dispatches add to one word, from whichever thread resumes the stream; a step's end counts into another, written only by
 * the stream's steps, which never overlap. A stream that stays where it is costs each step one atomic add and one store,
 * each on a line its writer keeps.
 */
@Queue
internal class StreamSeat(
    private val loop: CoroutineDispatcher,
    private val workers: CoroutineDispatcher,
    start: StreamSide,
    private val steer: Steer,
    /** Where the stream's moves and holds are written: the connection's trail, one for all its streams. */
    private val log: SeatLog,
    private val stream: Long,
) : CoroutineDispatcher(),
    SeatReport {
    /** The stream's operation on the log. */
    private val op = log.newOp()

    private val word = AtomicLong(SeatWord.at(start).packed)

    /** Steps ended: written by the end of each, one at a time, and read by the move. */
    private val ended = AtomicLong(0L)

    /** The side the steer last wanted: read and written by the stream's steps only. */
    private var wanted = start

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) = when (SeatWord(word.addAndFetch(SeatWord.DISPATCHED_ONE)).side) {
        StreamSide.Loop -> loop.dispatch(context, block)
        StreamSide.Workers -> workers.dispatch(context, block)
    }

    /** The end of a step dispatched here, which took [nanos] and ended at [at]: one over [boundNanos] is reported held. */
    fun stepped(
        nanos: Long,
        boundNanos: Long,
        at: Long,
    ) {
        if (nanos >= boundNanos) held(side(), nanos)
        val done = ended.load() + 1
        ended.store(done)
        steered(done, steer.stepped(nanos, at, this))
    }

    /** The end of the stream's first step, run where it was started, not dispatched here. */
    fun firstStepped(nanos: Long) = steered(ended.load(), steer.steppedInPass(nanos, this))

    fun side(): StreamSide = SeatWord(word.load()).side

    private fun steered(
        done: Long,
        steerWants: StreamSide,
    ) {
        wanted = steerWants
        while (true) {
            val now = SeatWord(word.load())
            // A step dispatched and not ended runs, or waits, on the side now: the move waits for the last to end.
            if (now.side == wanted || now.dispatched != done) return
            if (word.compareAndSet(now.packed, now.on(wanted).packed)) return
        }
    }

    override fun moved(
        to: StreamSide,
        why: MoveWhy,
    ) = log.moved(op, stream, to, why)

    override fun held(
        on: StreamSide,
        nanos: Long,
    ) = log.held(op, stream, on, nanos)

    override fun toString(): String = "StreamSeat(${side()})"
}

internal interface SeatReport {
    /** The stream's next steps go [to] its loop or its workers, for [why]. */
    fun moved(
        to: StreamSide,
        why: MoveWhy,
    )

    /** A step of the stream held its thread, [on] its loop or its workers, for [nanos]. */
    fun held(
        on: StreamSide,
        nanos: Long,
    )
}

/** Where the seats of a connection's streams write what their handlers did: one per connection, told each stream's [op]. */
internal interface SeatLog {
    /** A new operation, for one stream's handler. */
    fun newOp(): Int

    /** The handler [op] of [stream] moved [to] its loop or its workers, for [why]. */
    fun moved(
        op: Int,
        stream: Long,
        to: StreamSide,
        why: MoveWhy,
    )

    /** A step of the handler [op] of [stream] held its thread, [on] its loop or its workers, for [nanos]. */
    fun held(
        op: Int,
        stream: Long,
        on: StreamSide,
        nanos: Long,
    )

    /** Writes nothing. */
    object None : SeatLog {
        override fun newOp(): Int = 0

        override fun moved(
            op: Int,
            stream: Long,
            to: StreamSide,
            why: MoveWhy,
        ) = Unit

        override fun held(
            op: Int,
            stream: Long,
            on: StreamSide,
            nanos: Long,
        ) = Unit
    }
}

/** Where a stream's steps should run: told of each step as it returns, never of two at once. */
internal interface Steer {
    /** A step of [nanos] ended at [at] on the loop's clock: the side the stream's next steps should run on. */
    fun stepped(
        nanos: Long,
        at: Long,
        report: SeatReport,
    ): StreamSide

    /**
     * As [stepped], for a step that ended inside the loop's own pass, where its last window is the loop's current one and no
     * gap has aged it.
     */
    fun steppedInPass(
        nanos: Long,
        report: SeatReport,
    ): StreamSide
}
