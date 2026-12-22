@file:OptIn(ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.Clocks
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/**
 * A clock a test moves by hand: a sleeper wakes exactly when [advance] passes its time, on any thread, with no relation to
 * real time. The owner reads its limits on it, so a graceful limit passes when the test says and never because time went by.
 */
internal class HandClock : Clock {
    private class Sleeper(
        val at: Long,
        val wake: CompletableDeferred<Unit> = CompletableDeferred(),
    )

    /** Every instant a sleeper asked to be woken at, in the order they asked: what a test says the code under test waited for. */
    val sleeps = Channel<Nanos>(Channel.UNLIMITED)

    private val time = AtomicLong(0L)
    private val sleepers = AtomicReference<List<Sleeper>>(emptyList())

    /** Each sleep a caller began on this clock, in order: what it asked to wait until (a test reads it to know the wait is armed). */
    val sleeps = Channel<Nanos>(Channel.UNLIMITED)

    override fun now(): Nanos = Nanos(time.load())

    override suspend fun sleepUntil(time: Nanos) {
        if (time.raw <= this.time.load()) return
        sleeps.trySend(time)
        val sleeper = Sleeper(time.raw)
        sleeps.trySend(time)
        while (true) {
            val seen = sleepers.load()
            if (sleepers.compareAndSet(seen, seen + sleeper)) break
        }
        if (time.raw <= this.time.load()) sleeper.wake.complete(Unit)
        sleeper.wake.await()
    }

    /** Moves time forward by [by] and wakes every sleeper whose time is reached. */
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

    fun config(): TransportConfig = TransportConfig.Default.withClocks(Clocks(this, Clocks.System.wall))
}
