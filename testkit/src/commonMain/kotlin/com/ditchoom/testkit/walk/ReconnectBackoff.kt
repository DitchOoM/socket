package com.ditchoom.testkit.walk

import com.ditchoom.io.testkit.echo.DeviceSignals
import com.ditchoom.io.testkit.echo.NetworkChanges
import com.ditchoom.outcome.Value
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * How long a walk lane waits before its next connection attempt.
 *
 * Within [fastWindow] of a change of the device's network the wait is [fast]: the route the last
 * attempt lacked may be back already, and a handshake costs less than the wait. Otherwise it climbs
 * from [min], doubling up to [max] while attempts end within [shortLived], and returns to [min] after
 * one that lived longer. Any change since the last plan starts the climb again from [min].
 *
 * A wait ends early, at once, on a change it was not planned from — whether that change lands while
 * the lane sleeps or between the plan and the sleep.
 *
 * One per lane, called only from that lane's coroutine. [clock] is the clock [device] is stamped on.
 */
public class ReconnectBackoff(
    private val device: DeviceSignals,
    private val clock: () -> Duration,
    private val min: Duration = 3.seconds,
    private val max: Duration = 60.seconds,
    private val shortLived: Duration = 30.seconds,
    private val fast: Duration = 200.milliseconds,
    private val fastWindow: Duration = 5.seconds,
) {
    /** Where the slow wait stands. */
    private sealed interface Ladder {
        /** The next slow wait is [min]. */
        data object Fresh : Ladder

        data class Waited(
            val last: Duration,
        ) : Ladder
    }

    private var ladder: Ladder = Ladder.Fresh

    /** The reading the last plan was made from. */
    private var planned: NetworkChanges = device.networkChanges.value

    /** The wait after an attempt that lived [lived]. */
    public fun next(lived: Duration): ReconnectWait {
        val changes = device.networkChanges.value
        if (changes.count != planned.count) ladder = Ladder.Fresh
        planned = changes
        val sinceChange = clock() - changes.lastAt
        if (sinceChange < fastWindow) return ReconnectWait.NetworkChanged(fast, lived, changes, sinceChange)
        val delay =
            when (val climbed = ladder) {
                Ladder.Fresh -> min
                is Ladder.Waited -> if (lived < shortLived) minOf(climbed.last * 2, max) else min
            }
        ladder = Ladder.Waited(delay)
        return ReconnectWait.Backoff(delay, lived, changes)
    }

    /** Sleep out [wait], or until the device's network changes past the reading it was planned from. */
    public suspend fun wait(wait: ReconnectWait): WaitEnd {
        val start = clock()
        return merge<WaitEnd>(
            flow<WaitEnd> {
                delay(wait.delay)
                emit(WaitEnd.Elapsed)
            },
            device.networkChanges
                .filter { it.count != wait.from.count }
                .map { WaitEnd.NetworkChanged(after = clock() - start, planned = wait.delay) },
        ).first()
    }
}

/** One planned reconnect wait, and the `RECONNECTING` line that announces it. */
public sealed interface ReconnectWait {
    public val delay: Duration

    /** How long the attempt before it lived. */
    public val lived: Duration

    /** The device network reading it was planned from. */
    public val from: NetworkChanges

    public val line: String

    /** A step of the doubling ladder. */
    @Value
    public class Backoff(
        override val delay: Duration,
        override val lived: Duration,
        override val from: NetworkChanges,
    ) : ReconnectWait {
        override val line: String
            get() = "RECONNECTING in ${delay.label} (last attempt lived ${lived.inWholeMilliseconds}ms)"
    }

    /** The fast retry while the device's network changed [sinceChange] ago. */
    @Value
    public class NetworkChanged(
        override val delay: Duration,
        override val lived: Duration,
        override val from: NetworkChanges,
        val sinceChange: Duration,
    ) : ReconnectWait {
        override val line: String
            get() =
                "RECONNECTING in ${delay.label} (network changed ${sinceChange.inWholeMilliseconds}ms ago; " +
                    "last attempt lived ${lived.inWholeMilliseconds}ms)"
    }
}

/** How a reconnect wait ended. */
public sealed interface WaitEnd {
    /** It ran its whole delay. */
    public data object Elapsed : WaitEnd

    /** The device's network changed [after] into a wait [planned] to last longer. */
    @Value
    public class NetworkChanged(
        val after: Duration,
        val planned: Duration,
    ) : WaitEnd {
        public val line: String
            get() = "RECONNECT-EARLY network changed ${after.inWholeMilliseconds}ms into the ${planned.label} wait"
    }
}

/** A wait as a log line names it: whole seconds, or milliseconds under one. */
internal val Duration.label: String
    get() = if (this < 1.seconds) "${inWholeMilliseconds}ms" else "${inWholeSeconds}s"
