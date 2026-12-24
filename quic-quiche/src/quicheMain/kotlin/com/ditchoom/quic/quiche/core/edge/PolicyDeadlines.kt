@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.Clocks
import com.ditchoom.io.Deadline
import com.ditchoom.io.loop.Confined
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.after
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/** How long each read or write under [policy] may wait. */
internal fun deadlineOf(policy: Deadline): Duration = policy.toDuration()

/**
 * When a sending call gives up. Its bound counts the time without progress: the wait for the turn and the first wait for room have one bound
 * between them, however many waits they are. Once a part of the message is queued ([partQueued]), every byte quiche takes of the queue
 * starts the bound anew, through the rest of the message, all of its buffers and the wait for our FIN: a reader that is slow but keeps
 * taking never loses the write, and one that stops ends it a bound after its last byte.
 */
internal sealed interface CallEnd {
    data object Never : CallEnd

    class Bounded(
        val count: BoundCount,
    ) : CallEnd

    companion object {
        fun of(
            policy: Deadline,
            clocks: Clocks,
        ): CallEnd = if (deadlineOf(policy).isInfinite()) Never else Bounded(BoundCount(deadlineOf(policy), clocks))
    }
}

/** The [bound] of one sending call and when it passes: the call's alone, from its first step to its last. */
@Confined
internal class BoundCount(
    private val bound: Duration,
    clocks: Clocks,
) {
    private enum class Counts { FromTheCall, FromTheLastTake }

    private var counts = Counts.FromTheCall

    var end: Nanos = clocks.monotonic.now().after(bound)
        private set

    /** What a take of quiche's gives a wait of this call, counted from the take: nothing while no byte of its message is queued. */
    val afresh: Duration
        get() =
            when (counts) {
                Counts.FromTheCall -> Duration.ZERO
                Counts.FromTheLastTake -> bound
            }

    fun takesCount() {
        counts = Counts.FromTheLastTake
    }

    fun startsAnew(clocks: Clocks) {
        if (counts == Counts.FromTheLastTake) end = clocks.monotonic.now().after(bound)
    }
}

/** A part of the call's message, or its FIN, is queued: from now on what quiche takes counts for it. */
internal fun CallEnd.partQueued(): CallEnd = also { if (it is CallEnd.Bounded) it.count.takesCount() }

/** A wait of the call ended with room, so quiche took bytes: the bound starts anew if a part of the message was queued by then. */
internal fun CallEnd.tookSome(clocks: Clocks) {
    if (this is CallEnd.Bounded) count.startsAnew(clocks)
}

/** What a take of quiche's gives a wait of this call, counted from the take. */
internal fun CallEnd.afresh(): Duration =
    when (this) {
        CallEnd.Never -> Duration.INFINITE
        is CallEnd.Bounded -> count.afresh
    }

/** What is left on [clocks], zero once the end came. */
internal fun CallEnd.left(clocks: Clocks): Duration =
    when (this) {
        CallEnd.Never -> Duration.INFINITE
        is CallEnd.Bounded -> (count.end.raw - clocks.monotonic.now().raw).nanoseconds.coerceAtLeast(Duration.ZERO)
    }

/** As a wait takes it. */
internal fun CallEnd.on(clocks: Clocks): Until =
    when (this) {
        CallEnd.Never -> Until.Never(clocks)
        is CallEnd.Bounded -> Until.At(clocks, count.end)
    }
