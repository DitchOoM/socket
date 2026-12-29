@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.h3

import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * How many streams are blocked on the QPACK encoder stream right now (RFC 9204 §2.1.2), against the
 * `SETTINGS_QPACK_BLOCKED_STREAMS` we advertised. One compare-and-set decides each entry, so two streams racing for the
 * last place cannot both get it and a leaving stream cannot be counted twice: no lock, no window between the test and the
 * count.
 */
internal class QpackBlockedStreams {
    private val blocked = AtomicInt(0)

    /** Streams blocked now. */
    val count: Int get() = blocked.load()

    /** Takes a place if fewer than [limit] are taken; false, taking none, when [limit] streams are blocked already. [afterLoad] runs between reading the count and trying to change it, for a test to interleave there. */
    fun tryEnter(
        limit: Long,
        afterLoad: () -> Unit = {},
    ): Boolean {
        while (true) {
            val now = blocked.load()
            if (now >= limit) return false
            afterLoad()
            if (blocked.compareAndSet(now, now + 1)) return true
        }
    }

    /** Gives back a place [tryEnter] took. */
    fun leave() {
        blocked.addAndFetch(-1).let { }
    }
}
