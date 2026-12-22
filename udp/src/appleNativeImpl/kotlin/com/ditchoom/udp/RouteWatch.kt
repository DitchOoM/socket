@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.udp

import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The route a Network.framework connection was last heard on. The framework reports the path as it first attaches it and on updates
 * that change nothing, so a report is a route change only when a route was heard before and this one differs from it.
 */
internal class RouteWatch {
    private val last = AtomicLong(NONE)

    /** Remembers [signature]; whether it replaced a different one that had been heard. */
    fun heard(signature: Long): Boolean {
        val before = last.exchange(signature)
        return before != NONE && before != signature
    }

    private companion object {
        /** No route has been heard yet. */
        const val NONE = Long.MIN_VALUE
    }
}
