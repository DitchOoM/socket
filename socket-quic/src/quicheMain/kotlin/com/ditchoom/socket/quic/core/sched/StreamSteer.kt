package com.ditchoom.socket.quic.core.sched

import com.ditchoom.socket.quic.core.observe.Confined
import com.ditchoom.socket.quic.core.observe.LoopCounts
import com.ditchoom.socket.quic.core.observe.LoopLoad
import com.ditchoom.socket.quic.core.observe.LoopWindow
import com.ditchoom.socket.quic.core.observe.StreamSide

/**
 * Where one stream's handler steps should run, from what they cost and how busy their loop is. It reads no clock: each
 * step's time is the one its pool measured, and the loop's load is the window the loop last closed.
 *
 * - On the loop, a stream goes to the workers after [LONG_STEPS] steps of [LONG_STEP_NANOS] or more; or once its steps took
 *   [HOG_STREAM_NANOS] of the loop's current window while the loop was busier than calm and handler steps took
 *   [HOG_LOOP_PERMILLE] of its last, half of it other streams'; or while
 *   the loop was [SATURATED_PERMILLE] busy two windows running.
 * - On the workers, it comes back after [need] windows in a row in which its steps were short and its loop was
 *   calm; each return doubles [need], up to [MAX_NEED], so a load that alternates moves a stream ever more rarely.
 *
 * Confined to the stream's steps, which never overlap: each runs after the last returned, on whichever thread.
 */
@Confined
internal class StreamSteer(
    private val load: LoopLoad,
    start: StreamSide,
    /** Told of each change of the side wanted. */
    private val report: SeatReport = SeatReport.None,
) : Steer {
    private var wanted = start

    /** The loop window the counts below are of. */
    private var window = load.window().number
    private var spent = 0L

    /** The share of a loop window its steps took in the window last closed, per mille: what of its loop's is its own. */
    private var lastPermille = 0
    private var longest = 0L

    /** Long steps since the stream's last calm window. */
    private var longSteps = 0
    private var calm = 0
    private var need = FIRST_NEED

    override fun stepped(nanos: Long): StreamSide {
        val now = load.window()
        if (now.number != window) closed(now)
        spent += nanos
        if (nanos > longest) longest = nanos
        if (nanos >= LONG_STEP_NANOS) longSteps++
        // What the stream is moving to counts, not where this step ran: steps queued before a move still run there.
        val next =
            when (wanted) {
                StreamSide.Loop -> if (offLoop(now)) StreamSide.Workers else StreamSide.Loop
                StreamSide.Workers -> if (calm >= need) StreamSide.Loop else StreamSide.Workers
            }
        if (next != wanted) {
            // Calm windows count from a move: the ones before it were calm on a loop that then was not.
            calm = 0
            if (next == StreamSide.Loop) need = minOf(MAX_NEED, need * 2)
            wanted = next
            report.moved(next)
        }
        return next
    }

    private fun offLoop(now: LoopWindow): Boolean =
        longSteps >= LONG_STEPS ||
            now.sustainedBusyPermille >= SATURATED_PERMILLE ||
            (
                spent >= HOG_STREAM_NANOS &&
                    now.sustainedBusyPermille >= CALM_LOOP_PERMILLE &&
                    now.handlerPermille >= HOG_LOOP_PERMILLE &&
                    now.handlerPermille - lastPermille >= HOG_LOOP_PERMILLE / 2
            )

    /** The loop closed a window since this stream's last step: the stream's own was calm or not. */
    private fun closed(now: LoopWindow) {
        // Calm when the loop is under every bound that moves a stream, by a margin, and the stream's steps were short. Its
        // own share is not weighed: steps on the workers run slower than on the loop, and a return that pushes the loop
        // back over a bound costs one more move, each rarer than the last.
        val quiet =
            longest < LONG_STEP_NANOS / 4 &&
                now.sustainedBusyPermille < CALM_LOOP_PERMILLE &&
                now.handlerPermille < HOG_LOOP_PERMILLE / 2
        calm = if (quiet) calm + 1 else 0
        if (quiet) longSteps = 0
        window = now.number
        lastPermille = (spent * PER_MILLE / LoopCounts.LOAD_WINDOW_NANOS).toInt()
        spent = 0L
        longest = 0L
    }

    companion object {
        /** Where a new stream starts: on its loop, unless that loop is saturated, or busier than calm with handler steps. */
        fun startOn(window: LoopWindow): StreamSide {
            val busy = window.sustainedBusyPermille
            val crowded = busy >= SATURATED_PERMILLE || (busy >= CALM_LOOP_PERMILLE && window.handlerPermille >= HOG_LOOP_PERMILLE)
            return if (crowded) StreamSide.Workers else StreamSide.Loop
        }

        /** A step this long holds the loop's other connections too long. */
        const val LONG_STEP_NANOS = 2_000_000L

        /**
         * Long steps that move a stream, with no calm window between them: two, as one alone may be a pause of the whole
         * process (a collection) that the step happened to span.
         */
        const val LONG_STEPS = 2

        /**
         * A stream whose steps took this much of the loop's current window moves, on a loop busier than calm whose handler
         * steps took [HOG_LOOP_PERMILLE] of its last, half of that other streams': a loop with time to spare holds nobody
         * up for long, and a stream alone on its loop holds up nobody's handler.
         */
        const val HOG_STREAM_NANOS = LoopCounts.LOAD_WINDOW_NANOS / 32

        /** The share of a loop's window in handler steps above which its heaviest streams move. */
        const val HOG_LOOP_PERMILLE = 250

        /** A loop this busy moves every stream that steps on it. */
        const val SATURATED_PERMILLE = 900

        /** A loop under this share busy counts calm. */
        const val CALM_LOOP_PERMILLE = 600

        /** Calm windows a stream needs before its first return to the loop. */
        const val FIRST_NEED = 4

        /** The most calm windows a return can need: about 41 s of the loop's windows. */
        const val MAX_NEED = 4096

        private const val PER_MILLE = 1_000L
    }
}
