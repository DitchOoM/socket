@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, InternalIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.transport

import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.Delivery
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Unfinished
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/**
 * A clock the test advances by hand: a sleeper wakes exactly when [advance] passes its time, on any thread, with no relation
 * to real time. The owner reads its limits and its spread on it.
 */
class ManualClock : Clock {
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
        // advance may have passed this time between the check above and the registration: nobody else would wake it then.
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

/** What happened, in order, from any thread. */
class EventLog {
    private val events = AtomicReference<List<String>>(emptyList())

    fun add(event: String) {
        while (true) {
            val seen = events.load()
            if (events.compareAndSet(seen, seen + event)) return
        }
    }

    val all: List<String> get() = events.load()
}

/** An unfinished connection as one protocol would report it: each item with where it stands in that protocol's own words. */
class FakeUnfinished(
    override val at: Where.Link,
    override val why: UnfinishedWhy,
    val items: List<Pair<String, Delivery>>,
) : Unfinished {
    override fun describe(out: FactWriter) {
        items.forEach { (name, delivery) -> out.put(name, Shown(delivery.toString())) }
    }
}

/**
 * A connection the test holds by hand: its graceful end waits for [release], and every call and its cancel are logged.
 * [leaves] is what it reports undelivered, as (item, where it stood).
 */
class FakeOwned(
    name: String,
    private val log: EventLog,
    override val onThrow: OnThrow = OnThrow.Cut,
    private val leaves: List<Pair<String, Delivery>> = emptyList(),
    private val unseen: Boolean = false,
) : Owned {
    override val at: Where.Link = Where.Link(name)

    val gracefulStarted = CompletableDeferred<ScopeEnd>()
    val gracefulCancelled = CompletableDeferred<Unit>()
    val immediateStarted = CompletableDeferred<Pair<ScopeEnd, UnfinishedWhy>>()

    /** Lets the graceful end finish. */
    val release = CompletableDeferred<Unit>()

    override suspend fun endGracefully(
        by: ScopeEnd,
        within: Duration,
    ): ShutdownReport {
        log.add("graceful:${at.name}")
        gracefulStarted.complete(by)
        try {
            release.await()
        } catch (e: CancellationException) {
            log.add("graceful-cancelled:${at.name}")
            gracefulCancelled.complete(Unit)
            throw e
        }
        return ShutdownReport.Clean.Confirmed
    }

    override suspend fun endImmediately(
        by: ScopeEnd,
        why: UnfinishedWhy,
    ): ShutdownReport {
        log.add("immediate:${at.name}:${why::class.simpleName}")
        immediateStarted.complete(by to why)
        return when {
            leaves.isNotEmpty() -> shutdownReportOf(FakeUnfinished(at, why, leaves), if (unseen) 1 else 0)
            unseen -> handedOver()
            else -> ShutdownReport.Clean.Confirmed
        }
    }
}
