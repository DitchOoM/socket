@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.within
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlinx.coroutines.sync.Mutex
import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * Whose turn it is on a direction that takes a message in several steps (TLS records, one buffer at a time): one write, or the finish, from
 * its first step to its last, in the order they asked. What a direction with a queue of its own has from [PackingWriter].
 */
@InternalIoApi
@JvmInline
value class MessageTurn private constructor(
    private val order: Mutex,
) {
    constructor() : this(Mutex())

    /** The turn at once, with no wait and nothing allocated: whether it was free. */
    fun tryTake(): Boolean = order.tryLock()

    /**
     * Waits for the turn: what is left of [bound], counted on [clock], once it came, or [PASSED] when [bound] ran out first (the turn is not held then, and
     * nothing of the message went). A cancelled wait leaves no trace.
     */
    suspend fun take(
        bound: Duration,
        clock: Clock,
    ): Duration {
        if (order.tryLock()) return bound
        if (bound.isInfinite()) {
            take()
            return bound
        }
        val asked = clock.now()
        // The bound may run out as the turn comes: the turn is ours whenever the lock was taken, whatever the wait answered.
        var held = false
        try {
            clock.within(bound, { }) {
                order.lock()
                held = true
            }
        } catch (e: Throwable) {
            if (held) order.unlock()
            throw e
        }
        if (!held) return PASSED
        val left = bound - (clock.now().raw - asked.raw).nanoseconds
        if (left.isPositive()) return left
        order.unlock()
        return PASSED
    }

    /** Waits for the turn however long the messages ahead take: each has its own bound. */
    suspend fun take() = order.lock()

    fun give() = order.unlock()

    /** Runs [block] in the turn, after [take]. */
    suspend inline fun <T> holding(block: () -> T): T {
        take()
        try {
            return block()
        } finally {
            give()
        }
    }

    companion object {
        /** The bound ran out before the turn came: no wait has less than nothing left. */
        val PASSED: Duration = -Duration.INFINITE
    }
}
