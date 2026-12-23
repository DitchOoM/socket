package com.ditchoom.tcp

import kotlin.concurrent.AtomicInt
import kotlin.concurrent.AtomicLong

/**
 * The last errnos that became a failure, and the calls they came from, for a failure report: an outcome such as `Lost(Other)` keeps neither.
 * Written only when a call failed; a report reads it without ordering.
 */
internal object ErrnosSeen {
    private const val KEPT = 16
    private val next = AtomicInt(0)
    private val slots = Array(KEPT) { AtomicLong(0L) }

    fun note(
        errno: Int,
        operation: String,
    ) {
        val at = next.getAndIncrement() and Int.MAX_VALUE
        slots[at % KEPT].value = (siteOf(operation).ordinal + 1L shl Int.SIZE_BITS) or errno.toLong()
    }

    /** One line, oldest first: `Write errno=11`. */
    fun describe(): String {
        val end = next.value and Int.MAX_VALUE
        val seen = (maxOf(0, end - KEPT) until end).map { slots[it % KEPT].value }.filter { it != 0L }
        if (seen.isEmpty()) return "errnos that became failures: none"
        return "errnos that became failures (the last ${seen.size}, oldest first): " +
            seen.joinToString { "${SITES[(it shr Int.SIZE_BITS).toInt() - 1].name} errno=${it.toInt()}" }
    }

    private val SITES = com.ditchoom.transport.SocketOperation.entries
}
