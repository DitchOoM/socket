package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi

/**
 * The tokens a wait found ready, in an array the loop reads by position, each with the poller's ready bits:
 * a [java.nio.channels.SelectionKey]'s ready ops on the JDK stack, none from a poller that reports only readability.
 *
 * It keeps every one it is given, and grows once for a wait that reports more than any before. A selector names sockets that stay ready in the
 * same order at every wait, so those a full list dropped would be the same ones each time. How many one wait reports is the poller's to bound.
 */
@LoopOnly
@InternalIoApi
class ReadyTokens(
    /** How many it holds before it grows. */
    room: Int,
) {
    private var tokens = IntArray(room)
    private var ops = IntArray(room)
    private var filled = 0

    val count: Int get() = filled

    fun tokenAt(i: Int): Int = tokens[i]

    /** The ready bits the poller reported with the token at [i]. */
    fun opsAt(i: Int): Int = ops[i]

    fun clear() {
        filled = 0
    }

    fun add(token: Int) = add(token, 0)

    /** As [add], with the poller's [ready] bits for it. */
    fun add(
        token: Int,
        ready: Int,
    ) {
        if (filled == tokens.size) grow()
        tokens[filled] = token
        ops[filled++] = ready
    }

    private fun grow() {
        val size = maxOf(tokens.size * 2, 1)
        tokens = tokens.copyOf(size)
        ops = ops.copyOf(size)
    }
}
