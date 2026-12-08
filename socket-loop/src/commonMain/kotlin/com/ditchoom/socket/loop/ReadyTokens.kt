package com.ditchoom.socket.loop

/**
 * The tokens a wait found ready, in a preallocated array the loop reads by position, each with the poller's ready bits:
 * a [java.nio.channels.SelectionKey]'s ready ops on the JDK stack, none from a poller that reports only readability.
 */
@LoopOnly
@InternalSocketLoopApi
class ReadyTokens(
    capacity: Int,
) {
    private val tokens = IntArray(capacity)
    private val ops = IntArray(capacity)
    private var filled = 0

    val count: Int get() = filled

    fun tokenAt(i: Int): Int = tokens[i]

    /** The ready bits the poller reported with the token at [i]. */
    fun opsAt(i: Int): Int = ops[i]

    fun clear() {
        filled = 0
    }

    /** A token beyond the capacity is dropped: its socket is still ready and shows up in the next wait. */
    fun add(token: Int) = add(token, 0)

    /** As [add], with the poller's [ready] bits for it. */
    fun add(
        token: Int,
        ready: Int,
    ) {
        if (filled == tokens.size) return
        tokens[filled] = token
        ops[filled++] = ready
    }

    /** Drops what was found for [token], whose socket left: whoever is given the token next was not found ready. */
    internal fun forget(token: Int) {
        for (i in 0 until filled) if (tokens[i] == token) ops[i] = 0
    }
}
