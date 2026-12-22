package com.ditchoom.quic.quiche.core.loop

/**
 * What a loop knows of the idle read buffers its connections keep: it hands the bank a timer of its own at construction ([armedBy]),
 * runs [sweep] when the bank asked for one, and frees what the bank holds when it stops ([close]). The bank itself is made by whoever
 * makes the loop and travels with it as the type [I] of its [RunningLoop] or [LoopSet], so the loop never names it.
 */
internal interface LoopIdle {
    /** The loop's timer: [arm] asks that [sweep] runs on the loop that many nanoseconds from now. Called once, before any connection. */
    fun armedBy(arm: (Long) -> Unit)

    fun sweep()

    fun close()

    /** How many buffers rest in the bank now: for a test or a report. */
    fun resting(): Int
}

/** A loop that keeps no idle read buffers for its connections (a test's). */
internal data object NoIdle : LoopIdle {
    override fun armedBy(arm: (Long) -> Unit) = Unit

    override fun sweep() = Unit

    override fun close() = Unit

    override fun resting() = 0
}
