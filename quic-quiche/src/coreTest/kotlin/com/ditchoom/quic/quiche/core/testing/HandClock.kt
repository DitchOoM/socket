@file:OptIn(ExperimentalSansIoApi::class, ExperimentalAtomicApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.CompletableDeferred
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/**
 * A clock that moves only when a test moves it, from any thread: a sleeper wakes exactly when [advance] passes its time.
 * What a test of a bound that real threads race against needs, where a clock confined to the test's thread would not do.
 */
internal class HandClock : Clock {
    private class Sleeper(
        val at: Long,
        val wake: CompletableDeferred<Unit> = CompletableDeferred(),
    )

    private val time = AtomicLong(0L)
    private val sleepers = AtomicReference<List<Sleeper>>(emptyList())

    /** The clocks a connect or a config holds to count its bounds on this clock; the wall clock is the machine's. */
    fun clocks(): Clocks = Clocks(this, Clocks.System.wall)

    override fun now(): Nanos = Nanos(time.load())

    override suspend fun sleepUntil(time: Nanos) {
        if (time.raw <= this.time.load()) return
        val sleeper = Sleeper(time.raw)
        while (true) {
            val seen = sleepers.load()
            if (sleepers.compareAndSet(seen, seen + sleeper)) break
        }
        if (time.raw <= this.time.load()) sleeper.wake.complete(Unit)
        sleeper.wake.await()
    }

    /** How many sleepers wait for the clock to reach their time. */
    fun sleeping(): Int = sleepers.load().size

    fun advance(by: Duration) {
        val now = time.addAndFetch(by.inWholeNanoseconds)
        while (true) {
            val seen = sleepers.load()
            val (due, rest) = seen.partition { it.at <= now }
            if (sleepers.compareAndSet(seen, rest)) {
                due.forEach { it.wake.complete(Unit) }
                return
            }
        }
    }
}
