package com.ditchoom.socket

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Whether this process itself stalled (overload, a GC pause, CPU starvation) around a timeout, so a timeout that the
 * network did not cause is not taken for one it did. Carried by [SocketTimeoutException.localStall] and by the QUIC
 * idle timeout.
 *
 * ```
 * when (val s = e.localStall) {
 *     is LocalStall.Observed.Seen -> shedLoad(s.worst)
 *     LocalStall.Observed.None -> reconnect()
 *     LocalStall.Unsupported -> reconnect()
 * }
 * ```
 *
 * `s is LocalStall.Observed` answers "did we watch".
 *
 * What [Observed.Seen] covers differs by transport today. A QUIC idle timeout is a deadline of the loop, so it carries
 * the lateness of the fire that ended the connection. A TCP read or write timeout on the owned loops is a coroutine
 * timer, so it is [Observed.Seen] only for a stall still in progress when the timeout fires; one that ended before it
 * is not seen.
 */
sealed interface LocalStall {
    /** The transport watched its own loop. */
    sealed interface Observed : LocalStall {
        /** The loop ran late: a deadline ran, or a pass has run, for [worst] longer than it should have. */
        data class Seen(
            val worst: Duration,
        ) : Observed

        /** The loop kept time: the silence was the network's. */
        data object None : Observed
    }

    /** The transport has no loop of its own to watch (NIO2, Network.framework). */
    data object Unsupported : LocalStall
}

/** A loop that runs a deadline or a pass this much late is called stalled; below it is scheduling noise. */
private val STALL_FLOOR = 50.milliseconds

/** [LocalStall.Observed.Seen] when a loop was late by [lateBy], [LocalStall.Observed.None] when it kept time. */
@InternalSocketApi
fun observedStall(lateBy: Duration): LocalStall.Observed =
    if (lateBy >=
        STALL_FLOOR
    ) {
        LocalStall.Observed.Seen(lateBy)
    } else {
        LocalStall.Observed.None
    }
