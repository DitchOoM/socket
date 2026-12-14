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

/** One word its writer publishes and any thread reads. */
@Published
private class PublishedLong(
    initial: Long,
) {
    private val word = AtomicLong(initial)

    fun publish(value: Long) = word.store(value)

    fun read(): Long = word.load()
}

/**
 * How busy a loop is: its last closed window (see [LoopCounts]). The loop's thread publishes it; any thread reads it, to
 * place a connection or a stream's handler. A loop closes a window only when it wakes, so one parked since its last window
 * has none to close: a reader that knows the time ([window] with `at`) takes a window closed [STALE_NANOS] ago or more as
 * the idle one or ones the loop's wake would have closed over the gap.
 */
@Published
internal class LoopLoad {
    private val last = PublishedLong(LoopWindow.NONE.packed)

    /** When [last] closed, on the loop's clock; stored before the window, so a reader of a window reads its time or a later one. */
    private val closedAt = PublishedLong(0L)

    /** Loop thread: [window] closed at [at], on the loop's clock. The time first, the window after: see [window]. */
    fun publish(
        window: LoopWindow,
        at: Long,
    ) {
        storeClosedAt(at)
        storeWindow(window)
    }

    /** One of [publish]'s two stores, apart so the order of them can be forced (and its reverse shown to break a reader). */
    internal fun storeClosedAt(at: Long) = closedAt.publish(at)

    /** The other of [publish]'s two stores. */
    internal fun storeWindow(window: LoopWindow) = last.publish(window.packed)

    /** One of [window]'s two loads, apart as the stores are. */
    internal fun loadWindow(): LoopWindow = LoopWindow(last.read())

    /** The other of [window]'s two loads. */
    internal fun loadClosedAt(): Long = closedAt.read()

    /**
     * Any thread: the last window the loop closed, whatever the time since. For a reader that has no time of its step, or
     * whose own thread is the loop's, inside the pass that closes the next ([windowAsClosed]).
     */
    fun window(): LoopWindow = loadWindow()

    /** The loop's thread, inside a pass: the window the loop last closed, which no gap has aged. */
    fun windowAsClosed(): LoopWindow = loadWindow()

    /**
     * Any thread, at [at] on the loop's clock: the last window the loop closed, or when it closed [STALE_NANOS] or more
     * before [at], the idle window the gap since made, numbered as the windows the gap spans: the loop was parked, or inside
     * one pass longer than that, and either way it was not busy in the time since. The window is loaded before its time, and
     * [publish] stores the time before the window, so the time read is the window's or a later one's: a reader never takes a
     * window just closed for one closed long ago (a later time only reads an older window as the window it was).
     */
    fun window(at: Long): LoopWindow {
        val window = loadWindow()
        return aged(window, loadClosedAt(), at)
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

        /** [window] closed at [closedAt], as read at [at]: itself, or the idle window of the gap since. */
        fun aged(
            window: LoopWindow,
            closedAt: Long,
            at: Long,
        ): LoopWindow {
            if (window.number == 0L) return window
            val since = at - closedAt
            return if (since < STALE_NANOS) window else LoopWindow.of(window.number + since / LoopCounts.LOAD_WINDOW_NANOS, 0, 0)
        }
    }
}
