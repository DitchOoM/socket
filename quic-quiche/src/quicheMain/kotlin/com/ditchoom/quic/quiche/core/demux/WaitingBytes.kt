@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.io.loop.Counter
import com.ditchoom.io.loop.Published
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * What arrived for one connection while it waits for an accept, as part of what arrived for [all] that wait. The datagrams' whole size is counted, as
 * the loop sees it without asking quiche: at least what the connection holds unread. Nothing is counted before [begins] or after [over], so an
 * accepted connection's datagram costs one read here.
 */
@Published
internal class WaitingBytes(
    private val all: Counter,
) {
    private val arrived = AtomicLong(NOT_YET)

    /** The connection is offered from now on. */
    fun begins() {
        arrived.compareAndSet(NOT_YET, BEGUN).let { }
    }

    /** Loop thread: a datagram of [bytes] bytes is the connection's. */
    fun arrived(bytes: Int) {
        while (true) {
            val now = arrived.load()
            if (now < BEGUN) return
            if (arrived.compareAndSet(now, now + bytes)) return all.add(bytes)
        }
    }

    /** Any thread: an accept has it, or it ended, or it is not kept. */
    fun over() {
        val was = arrived.exchange(OVER)
        if (was > BEGUN) all.add(BEGUN - was)
    }

    private companion object {
        const val OVER = 0L
        const val NOT_YET = 1L

        /** Counting: what is above this is the bytes. */
        const val BEGUN = 2L
    }
}
