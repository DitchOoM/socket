@file:OptIn(ExperimentalAtomicApi::class, ExperimentalSansIoApi::class, InternalIoApi::class, InternalSocketApi::class)

package com.ditchoom.http.h3

import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.clocks
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/** A clock that moves only when the test moves it; a sleeper wakes exactly when [advance] passes its time, on any thread. */
internal class ManualClock : Clock {
    private class Sleeper(
        val at: Long,
        val wake: CompletableDeferred<Unit> = CompletableDeferred(),
    )

    private val time = AtomicLong(0L)
    private val sleepers = AtomicReference<List<Sleeper>>(emptyList())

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

    /** Whether something waits for a time within [d] from now: the round trip, not the goodbye's own much longer limit. */
    fun sleepingWithin(d: Duration): Boolean = sleepers.load().any { it.at - time.load() <= d.inWholeNanoseconds }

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

    fun config(): TransportConfig = TransportConfig.Default.withClocks(Clocks(this, Clocks.System.wall)).withWorkers(Dispatchers.Unconfined)
}

/** For a server on this pair: its handlers run in the pair's own steps, on the thread that turns it, and its waits are counted in the pair's time. */
internal fun VirtualPair.serving(): TransportConfig = TransportConfig.Default.withWorkers(Dispatchers.Unconfined).withClocks(clocks())
