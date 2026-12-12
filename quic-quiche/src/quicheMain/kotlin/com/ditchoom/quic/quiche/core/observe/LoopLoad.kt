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
 * place a connection or a stream's handler. A loop parked since its last window keeps that window until its next wake
 * closes one.
 */
@Published
internal class LoopLoad {
    private val last = AtomicLong(LoopWindow.NONE.packed)

    fun publish(window: LoopWindow) = last.store(window.packed)

    /** Any thread: the last window the loop closed. */
    fun window(): LoopWindow = LoopWindow(last.load())

    /** Any thread: the share of the last window the loop spent in passes. */
    fun busyPermille(): Int = window().busyPermille
}
