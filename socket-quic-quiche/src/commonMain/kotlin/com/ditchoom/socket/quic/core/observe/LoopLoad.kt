@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.observe

import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * How busy a loop is: the share of its time spent in passes, in per mille, over its last closed window (see
 * [LoopCounts]). The loop's thread publishes it; any thread reads it to place a connection. A loop parked since its
 * last window keeps that window's share until its next wake closes one.
 */
@Published
internal class LoopLoad {
    private val share = AtomicInt(0)

    fun publish(busyPermille: Int) = share.store(busyPermille)

    /** Any thread: the share of the last window the loop spent in passes. */
    fun busyPermille(): Int = share.load()
}
