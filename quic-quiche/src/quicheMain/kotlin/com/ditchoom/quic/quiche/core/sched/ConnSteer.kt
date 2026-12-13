@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.io.loop.Published
import com.ditchoom.quic.quiche.core.observe.LoopLoad
import com.ditchoom.quic.quiche.core.observe.LoopWindow
import com.ditchoom.quic.quiche.core.observe.StreamSide
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.jvm.JvmInline

/**
 * Whether a connection's streams leave their saturated loop, all of them at once. A loop [StreamSteer.SATURATED_PERMILLE] busy
 * two windows running sends every stream of the connection to the workers, and they come back together after
 * [StreamSteer.FIRST_NEED] calm windows in a row, then twice as many each time, up to [StreamSteer.MAX_NEED].
 *
 * Together, not stream by stream: a connection with some streams on the loop and some on the workers hands each step of the
 * ones away across threads while the loop stays saturated by the rest. On a phone that costs more than either side alone
 * (1000 streams: 23.9k messages a second mixed, 27.2k all on the workers, 28.5k all on the loop).
 *
 * Any thread: each step of the connection's streams reads the loop's last window here, wherever it ran.
 */
@Published
internal class ConnSteer(
    private val load: LoopLoad,
) {
    private val word = AtomicLong(CrowdWord.of(StreamSide.Loop, load.window().number, calm = 0, needShift = 0, outings = 0).packed)

    /** The side the connection's streams are on together, after [now], the loop's last window. */
    fun side(now: LoopWindow): StreamSide {
        while (true) {
            val was = CrowdWord(word.load())
            val next = was.after(now)
            if (next.packed == was.packed || word.compareAndSet(was.packed, next.packed)) return next.side
        }
    }

    /** Where a new stream of the connection starts, from a step of it that ended at [at] on the loop's clock. */
    fun side(at: Long): StreamSide = side(load.window(at))

    /**
     * Where a new stream of the connection starts when no time is at hand: the side its streams' last steps left them on.
     * It reads no window, so a loop's stale one cannot move them.
     */
    fun settled(): StreamSide = now().side

    /** Any thread, reading no window: the side and the count of outings now, both from one word. */
    fun now(): CrowdWord = CrowdWord(word.load())
}

/**
 * A [ConnSteer]'s state: the side, the last window seen, calm windows since, how many a return needs (a power of two), and
 * how many times the streams left the loop together.
 */
@JvmInline
internal value class CrowdWord(
    val packed: Long,
) {
    val side: StreamSide get() = if (packed and SIDE == 0L) StreamSide.Loop else StreamSide.Workers
    private val number: Long get() = (packed ushr NUMBER_SHIFT) and NUMBER_MASK
    private val calm: Int get() = ((packed ushr CALM_SHIFT) and CALM_MASK).toInt()
    private val needShift: Int get() = ((packed ushr NEED_SHIFT) and NEED_MASK).toInt()

    /** How many times the connection's streams left the loop together, wrapping: compared only for change. */
    val outings: Int get() = ((packed ushr OUTINGS_SHIFT) and OUTINGS_MASK).toInt()

    fun after(now: LoopWindow): CrowdWord {
        val closed = (now.number and NUMBER_MASK) != number
        val quiet = now.sustainedBusyPermille < StreamSteer.CALM_LOOP_PERMILLE && now.handlerPermille < StreamSteer.HOG_LOOP_PERMILLE / 2
        val calmNow =
            if (!closed) {
                calm
            } else if (quiet) {
                minOf(calm + 1, CALM_MASK.toInt())
            } else {
                0
            }
        val need = StreamSteer.FIRST_NEED shl needShift
        return when (side) {
            StreamSide.Loop ->
                if (now.sustainedBusyPermille >= StreamSteer.SATURATED_PERMILLE) {
                    of(StreamSide.Workers, now.number, 0, needShift, outings + 1)
                } else {
                    of(StreamSide.Loop, now.number, calmNow, needShift, outings)
                }
            StreamSide.Workers ->
                if (calmNow >= need) {
                    of(StreamSide.Loop, now.number, 0, minOf(needShift + 1, MAX_NEED_SHIFT), outings)
                } else {
                    of(StreamSide.Workers, now.number, calmNow, needShift, outings)
                }
        }
    }

    companion object {
        private const val SIDE = 1L
        private const val NEED_SHIFT = 1
        private const val NEED_MASK = 0xFL
        private const val CALM_SHIFT = 5
        private const val CALM_MASK = 0x1FFFL
        private const val NUMBER_SHIFT = 18
        private const val NUMBER_MASK = (1L shl 30) - 1
        private const val OUTINGS_SHIFT = 48
        private const val OUTINGS_MASK = 0x7FFFL

        /** On the loop, never having left it. */
        val ON_THE_LOOP = of(StreamSide.Loop, number = 0L, calm = 0, needShift = 0, outings = 0)

        /** [StreamSteer.MAX_NEED] is [StreamSteer.FIRST_NEED] doubled this many times. */
        private const val MAX_NEED_SHIFT = 10

        fun of(
            side: StreamSide,
            number: Long,
            calm: Int,
            needShift: Int,
            outings: Int,
        ): CrowdWord =
            CrowdWord(
                (if (side == StreamSide.Loop) 0L else SIDE) or
                    (needShift.toLong() shl NEED_SHIFT) or
                    (calm.toLong() shl CALM_SHIFT) or
                    ((number and NUMBER_MASK) shl NUMBER_SHIFT) or
                    ((outings.toLong() and OUTINGS_MASK) shl OUTINGS_SHIFT),
            )
    }
}
