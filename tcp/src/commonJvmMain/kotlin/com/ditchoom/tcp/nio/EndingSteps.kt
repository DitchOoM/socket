package com.ditchoom.tcp.nio

import java.util.concurrent.atomic.AtomicReference

/** Which steps of a connection's end somebody has taken. */
internal enum class StepsTaken { None, Goodbye, Channel, Both }

/**
 * The steps of a connection's end that exactly one caller takes, whichever threads ask: each function answers true once. Both in one cell,
 * which is itself the atomic: an idle connection pays for every object it keeps.
 */
internal class EndingSteps : AtomicReference<StepsTaken>(StepsTaken.None) {
    /** Our goodbye: said, or given up by a reset. */
    fun decideGoodbye(): Boolean = take(alone = StepsTaken.Goodbye, other = StepsTaken.Channel)

    /** The end of the channel. */
    fun endChannel(): Boolean = take(alone = StepsTaken.Channel, other = StepsTaken.Goodbye)

    private fun take(
        alone: StepsTaken,
        other: StepsTaken,
    ): Boolean {
        while (true) {
            val taken = get()
            val then =
                when (taken) {
                    StepsTaken.None -> alone
                    other -> StepsTaken.Both
                    else -> return false
                }
            if (compareAndSet(taken, then)) return true
        }
    }
}
