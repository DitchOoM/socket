@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.observe

import com.ditchoom.io.loop.Published
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.jvm.JvmInline

/**
 * One closed load window of a loop (see [LoopCounts]): its number, the share of it the loop spent in passes, the share
 * it spent running handler steps, and the share of the two last windows it spent in passes at least, each in per mille.
 * One word, so a reader on any thread sees one window whole.
 */
@JvmInline
internal value class LoopWindow(
    val packed: Long,
) {
    /** The window's number, counted from 1 and wrapping, compared only for change; 0 before the loop closed one. */
    val number: Long get() = packed ushr NUMBER_SHIFT

    /** The share of the window the loop spent in passes. */
    val busyPermille: Int get() = (packed and PERMILLE_MASK).toInt()

    /** The share of the window the loop's thread spent in handler steps, which its passes include. */
    val handlerPermille: Int get() = ((packed ushr PERMILLE_BITS) and PERMILLE_MASK).toInt()

    /**
     * The share of this window and the one before it, the lesser, that the loop spent in passes: one window that a single
     * long pass (a handshake's signature, say) filled is not a busy loop.
     */
    val sustainedBusyPermille: Int get() = minOf(busyPermille, ((packed ushr (2 * PERMILLE_BITS)) and PERMILLE_MASK).toInt())

    companion object {
        private const val PERMILLE_BITS = 11
        private const val PERMILLE_MASK = (1L shl PERMILLE_BITS) - 1
        private const val NUMBER_SHIFT = 3 * PERMILLE_BITS

        /** Before the loop closed a window. */
        val NONE = LoopWindow(0L)

        fun of(
            number: Long,
            busyPermille: Int,
            handlerPermille: Int,
            /** The window before's share in passes: as busy as this one unless said. */
            busyBeforePermille: Int = busyPermille,
        ): LoopWindow =
            LoopWindow(
                ((number and NUMBER_MASK) shl NUMBER_SHIFT) or
                    (busyBeforePermille.permille() shl (2 * PERMILLE_BITS)) or
                    (handlerPermille.permille() shl PERMILLE_BITS) or
                    busyPermille.permille(),
            )

        private const val NUMBER_MASK = (1L shl (63 - NUMBER_SHIFT)) - 1

        private fun Int.permille(): Long = toLong().coerceIn(0L, PERMILLE_MASK)
    }
}

/**
 * How busy a loop is: its last closed window (see [LoopCounts]). The loop's thread publishes it; any thread reads it, to
 * place a connection or a stream's handler. A loop closes a window only when it wakes, so one parked since its last window
 * has none to close: a reader that knows the time ([window] with `at`) takes a window closed [STALE_NANOS] ago or more as
 * the idle one or ones the loop's wake would have closed over the gap.
 */
@Published
internal class LoopLoad {
    private val last = AtomicLong(LoopWindow.NONE.packed)

    /** When [last] closed, on the loop's clock; stored before the window, so a reader of a window reads its time or a later one. */
    private val closedAt = AtomicLong(0L)

    /** Loop thread: [window] closed at [at], on the loop's clock. */
    fun publish(
        window: LoopWindow,
        at: Long,
    ) {
        closedAt.store(at)
        last.store(window.packed)
    }

    /** Any thread: the last window the loop closed, whatever the time since. */
    fun window(): LoopWindow = LoopWindow(last.load())

    /**
     * Any thread, at [at] on the loop's clock: the last window the loop closed, or when it closed [STALE_NANOS] or more
     * before [at], the idle window the gap since made, numbered as the windows the gap spans: the loop was parked, or inside
     * one pass longer than that, and either way it was not busy in the time since. [JUST_RAN] reads the window as it is.
     */
    fun window(at: Long): LoopWindow {
        val window = LoopWindow(last.load())
        if (at == JUST_RAN || window.number == 0L) return window
        val since = at - closedAt.load()
        return if (since < STALE_NANOS) window else LoopWindow.of(window.number + since / LoopCounts.LOAD_WINDOW_NANOS, 0, 0)
    }

    /** Any thread: the share of the last window the loop spent in passes. */
    fun busyPermille(): Int = window().busyPermille

    companion object {
        /**
         * A window closed this long ago is stale: a running loop closes one within a window and the pass it ended in, so two
         * windows without one is a loop that was parked (or held by one long pass), and a reader in the pass that is
         * closing one is not taken for a reader after a gap.
         */
        const val STALE_NANOS = 2 * LoopCounts.LOAD_WINDOW_NANOS

        /** Read at no time: a reader on the loop's own thread, inside a pass, whose last window is the loop's current one. */
        const val JUST_RAN = Long.MIN_VALUE
    }
}
