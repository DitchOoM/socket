@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.io.loop

import com.ditchoom.io.LateLoop
import com.ditchoom.io.LateLoopSink
import com.ditchoom.io.LookClock
import com.ditchoom.io.LoopDebt
import com.ditchoom.io.LoopDebts
import com.ditchoom.io.LoopStands
import com.ditchoom.io.StuckLoop
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.OneShot
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.time.Duration
import com.ditchoom.sansio.Nanos as ClockNanos

/**
 * The look at a loop model checked: the loop leaves idle, looks come and somebody starts to listen, in every interleaving. Once all is done,
 * a loop that owes something and was not told has a look asked for: a stall is never forgotten between a look that ends and one that is asked for.
 */
class StuckWatchModel : WatchedLoop {
    private val wake = AtomicReference<LaneWake>(LaneWake { })
    private val pending = AtomicInteger()
    private val told = AtomicInteger()
    private val debts = AtomicInteger()

    private val clock =
        object : Clock {
            override fun now() = ClockNanos(0L)

            override suspend fun sleepUntil(time: ClockNanos) = Unit

            override fun wakeAt(
                time: ClockNanos,
                on: CoroutineContext,
                wake: LaneWake,
            ): OneShot {
                this@StuckWatchModel.wake.set(wake)
                pending.incrementAndGet()
                return OneShot { }
            }
        }

    private val watch = StuckWatch(this, LookClock(clock), boundNanos = 1L)

    override fun standing(): LoopStanding =
        if (debts.get() ==
            0
        ) {
            LoopStanding.Idle(NextDue.None, 0L)
        } else {
            LoopStanding.Owes(LoopStands.InKernel, LoopDebts(LoopDebt.Work, emptyList()), 1L)
        }

    override fun report(
        stuck: LoopStanding.Owes,
        still: Long,
        bound: Long,
    ) = StuckLoop("model", 1L, stuck.stands, stuck.owes, Duration.ZERO, Duration.ZERO, emptyList())

    /** Another thread hands the loop, which sleeps, work and wakes it. */
    @Operation(runOnce = true)
    fun workForASleepingLoop() {
        debts.set(1)
        watch.leftIdle()
    }

    @Operation(runOnce = true)
    fun listen() {
        watch.tell(
            object : LateLoopSink {
                override fun late(report: LateLoop) = Unit

                override fun stuck(report: StuckLoop) {
                    told.incrementAndGet()
                }
            },
        )
    }

    /** The timer's thread: the wake that was asked for last comes. */
    @Operation(nonParallelGroup = "timer")
    fun look() {
        if (pending.get() == 0) return
        pending.set(0)
        wake.get().wake()
    }

    @Validate
    fun aStallIsToldOrLookedAtAgain() {
        if (debts.get() == 0) return
        check(told.get() <= 1) { "told ${told.get()} times" }
        if (told.get() == 0) check(listens == 0 || watch.asked() != "none") { "the loop owes work, somebody listens, and nobody will look" }
    }

    private val listens: Int get() = if (watch.isListenedTo()) 1 else 0
}

class StuckWatchLincheckTest {
    @Test
    fun aStallIsNeverForgotten() =
        ModelCheckingOptions()
            .iterations(30)
            .invocationsPerIteration(3_000)
            .threads(3)
            .actorsPerThread(3)
            .actorsBefore(0)
            .actorsAfter(0)
            .check(StuckWatchModel::class)
}
