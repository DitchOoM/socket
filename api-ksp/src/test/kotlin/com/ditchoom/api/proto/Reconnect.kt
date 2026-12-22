package com.ditchoom.api.proto

/** How a resumable lane reconnects after the peer ends it. */
sealed interface Reconnect {
    /** Never reconnects. */
    data object Never : Reconnect

    /** Reconnects after a wait that grows from [initialMillis] up to [maxMillis]. */
    data class Backoff(
        val initialMillis: Long,
        val maxMillis: Long,
    ) : Reconnect

    /** Asks [decide] how long to wait after each [Drop]. */
    data class Decide(
        val decide: (Drop) -> ReconnectDecision,
    ) : Reconnect
}

/** One end of a lane, and how many times the lane has already reconnected. */
data class Drop(
    val end: End,
    val attempt: Int,
)

/** What a [Reconnect.Decide] answers for one [Drop]. */
sealed interface ReconnectDecision {
    /** Reconnects after [millis]. */
    data class ReconnectAfter(
        val millis: Long,
    ) : ReconnectDecision

    /** Does not reconnect. */
    data object Stop : ReconnectDecision
}
