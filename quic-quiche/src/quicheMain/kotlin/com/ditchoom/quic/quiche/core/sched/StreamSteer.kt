package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.io.loop.Confined
import com.ditchoom.quic.quiche.core.observe.LoopCounts
import com.ditchoom.quic.quiche.core.observe.LoopLoad
import com.ditchoom.quic.quiche.core.observe.LoopWindow
import com.ditchoom.quic.quiche.core.observe.MoveWhy
import com.ditchoom.quic.quiche.core.observe.StreamSide

/**
 * Where one stream's handler steps should run, from what they cost and how busy their loop is. It reads no clock: each
 * step's time and end are the ones its pool measured, and the loop's load is the window the loop last closed, or the idle
 * one a gap since it closed made ([LoopLoad.window]): a loop parked after a busy window is not busy for the first step after.
 *
 * - On the loop, a stream goes to the workers after [LONG_STEPS] steps of [LONG_STEP_NANOS] or more; or once its steps took
 *   [HOG_STREAM_NANOS] of the loop's current window while the loop was busier than calm and handler steps took
 *   [HOG_LOOP_PERMILLE] of its last, half of it other streams'.
 * - On the workers for those, it comes back after [needWindows] windows in a row in which its steps were short and its loop was
 *   calm; each return doubles [needWindows], up to [MAX_NEED], so a load that alternates moves a stream ever more rarely.
 * - Whatever its own steps, it is on the workers while its connection's streams are, all of them, as [crowd] steers them
 *   off a saturated loop.
 *
 * Confined to the stream's steps, which never overlap: each runs after the last returned, on whichever thread.
 */
@Confined
internal class StreamSteer(
    private val load: LoopLoad,
    /** Where the connection's streams are together. */
    private val crowd: ConnSteer,
    start: StreamSide,
) : Steer {
    private var wanted = start

    /** Where the stream's own steps want it, whatever its connection's streams do together. */
    private var own = StreamSide.Loop

    /** The loop window the counts below are of. */
    private var window = load.window().number
    private var spent = 0L

    /** The share of a loop window its steps took in the window last closed, per mille: what of its loop's is its own. */
    private var lastPermille = 0
    private var longest = 0L

    /** Long steps since the stream's last calm window. */
    private var longSteps = 0

    /** The last two long steps' times, for the reason of a move they cause. */
    private var previousLongMicros = 0
    private var latestLongMicros = 0

    /** Calm windows since the stream's last move, at most [MAX_NEED]: a short keeps the steer small (it is made once per placed stream). */
    private var calmWindows: Short = 0

    /** Calm windows the stream needs before its next return to the loop, at most [MAX_NEED]. */
    private var needWindows: Short = FIRST_NEED.toShort()

    override fun stepped(
        nanos: Long,
        at: Long,
        report: SeatReport,
    ): StreamSide = step(nanos, load.window(at), report)

    override fun steppedInPass(
        nanos: Long,
        report: SeatReport,
    ): StreamSide = step(nanos, load.windowAsClosed(), report)

    /** Each change of the side wanted is told to [report], the stream's seat. */
    private fun step(
        nanos: Long,
        now: LoopWindow,
        report: SeatReport,
    ): StreamSide {
        // This step ended in the window the loop just closed or in the one after it: when it closed since the stream's last
        // step, the step's time may already be in the closed window's handler share, and is then the stream's own in it.
        var ownShare = lastPermille
        if (now.number != window) {
            closed(now)
            ownShare = lastPermille + permille(nanos)
        }
        spent += nanos
        if (nanos > longest) longest = nanos
        if (nanos >= LONG_STEP_NANOS) {
            longSteps++
            previousLongMicros = latestLongMicros
            latestLongMicros = minOf(nanos / NANOS_PER_MICRO, MAX_MICROS).toInt()
        }
        // What the stream is moving to counts, not where this step ran: steps queued before a move still run there.
        val was = own
        val calmBefore = calmWindows.toInt()
        val needBefore = needWindows.toInt()
        val mine =
            when (own) {
                StreamSide.Loop -> if (leaves(now, ownShare)) StreamSide.Workers else StreamSide.Loop
                StreamSide.Workers -> if (calmWindows >= needWindows) StreamSide.Loop else StreamSide.Workers
            }
        if (mine != own) {
            // Calm windows count from a move: the ones before it were calm on a loop that then was not.
            calmWindows = 0
            if (mine == StreamSide.Loop) needWindows = minOf(MAX_NEED, needBefore * 2).toShort()
            own = mine
        }
        val next =
            when (crowd.side(now)) {
                StreamSide.Workers -> StreamSide.Workers
                StreamSide.Loop -> own
            }
        if (next != wanted) {
            wanted = next
            // The reason is made for the move alone: a step that moves nothing makes none.
            report.moved(
                next,
                when {
                    mine == was -> MoveWhy.Connection(now.sustainedBusyPermille)
                    was == StreamSide.Workers -> MoveWhy.Return(calmBefore, needBefore)
                    longSteps >= LONG_STEPS -> MoveWhy.LongSteps(longSteps, previousLongMicros.toLong(), latestLongMicros.toLong())
                    else -> MoveWhy.Hog(spent / NANOS_PER_MICRO, now.sustainedBusyPermille, now.handlerPermille, ownShare)
                },
            )
        }
        return next
    }

    private fun leaves(
        now: LoopWindow,
        ownShare: Int,
    ): Boolean = longSteps >= LONG_STEPS || hogs(now, ownShare)

    /** [ownShare] is the stream's part of [now]'s handler steps, per mille: the rest are other streams'. */
    private fun hogs(
        now: LoopWindow,
        ownShare: Int,
    ): Boolean =
        spent >= HOG_STREAM_NANOS &&
            now.sustainedBusyPermille >= CALM_LOOP_PERMILLE &&
            now.handlerPermille >= HOG_LOOP_PERMILLE &&
            now.handlerPermille - ownShare >= HOG_LOOP_PERMILLE / 2

    /** The loop closed a window since this stream's last step: the stream's own was calm or not. */
    private fun closed(now: LoopWindow) {
        // Calm when the loop is under every bound that moves a stream, by a margin, and the stream's steps were short. Its
        // own share is not weighed: steps on the workers run slower than on the loop, and a return that pushes the loop
        // back over a bound costs one more move, each rarer than the last.
        val quiet =
            longest < LONG_STEP_NANOS / 4 &&
                now.sustainedBusyPermille < CALM_LOOP_PERMILLE &&
                now.handlerPermille < HOG_LOOP_PERMILLE / 2
        calmWindows = if (quiet) minOf(calmWindows + 1, MAX_NEED).toShort() else 0
        if (quiet) longSteps = 0
        window = now.number
        lastPermille = permille(spent)
        spent = 0L
        longest = 0L
    }

    private fun permille(nanos: Long): Int = (nanos * PER_MILLE / LoopCounts.LOAD_WINDOW_NANOS).toInt()

    companion object {
        /**
         * Where a new stream starts, from a step that ended at [at] on the loop's clock: where its connection's streams are,
         * all on the workers off a saturated loop; else on the loop.
         */
        fun startOn(
            crowd: ConnSteer,
            at: Long,
        ): StreamSide = crowd.side(at)

        /** As [startOn], with no time at hand: where the connection's streams were left by their last steps. */
        fun startOn(crowd: ConnSteer): StreamSide = crowd.settled()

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

        /** A loop this busy two windows running moves every stream of each connection that steps on it ([ConnSteer]). */
        const val SATURATED_PERMILLE = 900

        /** A loop under this share busy counts calm. */
        const val CALM_LOOP_PERMILLE = 600

        /** Calm windows a stream needs before its first return to the loop. */
        const val FIRST_NEED = 4

        /** The most calm windows a return can need: about 41 s of the loop's windows. */
        const val MAX_NEED = 4096

        private const val PER_MILLE = 1_000L
        private const val NANOS_PER_MICRO = 1_000L

        /** The most microseconds a long step's time is kept as: 35 minutes. */
        private const val MAX_MICROS = 2_147_483_647L
    }
}
