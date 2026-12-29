@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch

/** A count any thread may add to and any thread may read. */
@Published
@InternalIoApi
class Counter {
    private val total = AtomicLong(0L)

    fun add(count: Int) {
        total.fetchAndAdd(count.toLong()).let { }
    }

    fun add(count: Long) {
        total.fetchAndAdd(count).let { }
    }

    fun increment() {
        total.fetchAndAdd(1L).let { }
    }

    fun decrement() {
        total.decrementAndFetch().let { }
    }

    fun value(): Long = total.load()
}
