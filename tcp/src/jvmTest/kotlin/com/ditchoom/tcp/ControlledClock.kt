@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.time.Duration

/**
 * A [Clock] that moves only when a test moves it, safe to read and sleep on from any thread. It remembers every time something
 * slept until, so a test can say when a wait began, and waits for one to begin without a delay.
 */
internal class ControlledClock : Clock {
    private class Sleeper(
        val until: Long,
        val continuation: CancellableContinuation<Unit>,
    )

    private val time = AtomicLong(0)
    private val sleepers = CopyOnWriteArrayList<Sleeper>()
    private val begun = Channel<Long>(Channel.UNLIMITED)
    private val history = CopyOnWriteArrayList<Long>()

    /** Every time a sleep was begun for, in the order they began. */
    val slept: List<Long> get() = history.toList()

    override fun now(): Nanos = Nanos(time.get())

    override suspend fun sleepUntil(time: Nanos) {
        history.add(time.raw)
        begun.trySend(time.raw)
        if (time.raw <= this.time.get()) return
        suspendCancellableCoroutine { continuation ->
            val sleeper = Sleeper(time.raw, continuation)
            sleepers.add(sleeper)
            continuation.invokeOnCancellation { sleepers.remove(sleeper) }
            // The clock may have moved past it while it was being added.
            if (time.raw <= this.time.get() && sleepers.remove(sleeper)) continuation.resume(Unit)
        }
    }

    /** Returns once something has slept until [time] (or did already). */
    suspend fun awaitSleepUntil(time: Duration) {
        if (time.inWholeNanoseconds in history) return
        while (begun.receive() != time.inWholeNanoseconds) Unit
    }

    /** Moves the clock forward by [by] and wakes every sleeper whose time has come. */
    fun advance(by: Duration) {
        val to = time.addAndGet(by.inWholeNanoseconds)
        for (sleeper in sleepers.filter { it.until <= to }) {
            if (sleepers.remove(sleeper)) sleeper.continuation.resume(Unit)
        }
    }
}
