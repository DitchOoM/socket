@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.udp

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.OneShot
import kotlinx.coroutines.Job
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test

/**
 * Two receivers begin to rest as the clock's wake comes, over the real [PauseTimer], model checked: when the time of both is past and the
 * clock has made every wake it was asked for, both go on, once, and the clock holds nothing.
 */
class PauseTimerModel {
    /** Wakes when [passes] says so. */
    private class HandClock : Clock {
        val at = AtomicLong(1)
        val wakes = AtomicReference<List<Held>>(emptyList())

        class Held(
            val time: Long,
            val wake: LaneWake,
        ) {
            val over = AtomicBoolean()
        }

        override fun now() = Nanos(at.get())

        override suspend fun sleepUntil(time: Nanos) = error("nobody sleeps here")

        override fun wakeAt(
            time: Nanos,
            on: CoroutineContext,
            wake: LaneWake,
        ): OneShot {
            val held = Held(time.raw, wake)
            wakes.updateAndGet { it + held }
            return OneShot { held.over.set(true) }
        }

        /** Every wake that is due, those asked for meanwhile too: whether there was one. */
        fun fires(): Boolean {
            var any = false
            while (true) {
                val due = wakes.get().firstOrNull { it.time <= at.get() && !it.over.get() } ?: return any
                if (due.over.compareAndSet(false, true)) due.wake.wake()
                any = true
            }
        }
    }

    private val clock = HandClock()
    private val timer = PauseTimer(clock, EmptyCoroutineContext)
    private val open = Job()
    private val began = AtomicInteger()
    private val wentOn = AtomicInteger()

    private fun rests(until: Long) {
        began.incrementAndGet()
        val rest: suspend () -> Unit = { timer.restUntil(Nanos(until), open) }
        rest.startCoroutine(
            object : Continuation<Unit> {
                override val context: CoroutineContext get() = EmptyCoroutineContext

                override fun resumeWith(result: Result<Unit>) {
                    result.getOrThrow()
                    wentOn.incrementAndGet()
                }
            },
        )
    }

    @Operation(runOnce = true)
    fun restsShortly() = rests(5)

    @Operation(runOnce = true)
    fun restsLonger() = rests(9)

    @Operation(runOnce = true)
    fun timePasses() {
        clock.at.set(6)
        clock.fires()
    }

    @Validate
    fun everyoneGoesOnWhenAllTimeIsPast() {
        clock.at.set(100)
        clock.fires()
        check(wentOn.get() == began.get()) { "${began.get()} rested, ${wentOn.get()} went on" }
        check(clock.wakes.get().all { it.over.get() }) { "the clock still holds a wake" }
    }
}

class PauseTimerLincheckTest {
    @Test
    fun nobodySleepsThroughItsTimeWhoeverBeginsToRestMeanwhile() =
        ModelCheckingOptions()
            .threads(3)
            .actorsPerThread(1)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(6)
            .invocationsPerIteration(600)
            .check(PauseTimerModel::class.java)
}
