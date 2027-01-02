@file:OptIn(
    com.ditchoom.transport.InternalSocketApi::class,
    EngineApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package com.ditchoom.testkit.app

import com.ditchoom.io.Clocks
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.testkit.testConfig
import com.ditchoom.testkit.virtualClocks
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Owned
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A clock that moves by [jump] right after the next read that follows [moveAfterNextRead]: the time that passes between one look at
 * the clock and the next. Every wait that is asked of it is kept, as the time it was asked for.
 */
private class MovingClock(
    private val inner: Clock,
    private val jump: Duration,
) : Clock {
    private var moved = 0L
    private var pending = false
    val waitsAskedFor = ArrayList<Long>()

    fun moveAfterNextRead() {
        pending = true
    }

    override fun now(): Nanos {
        val read = Nanos(inner.now().raw + moved)
        if (pending) {
            pending = false
            moved += jump.inWholeNanoseconds
        }
        return read
    }

    override suspend fun sleepUntil(time: Nanos) {
        waitsAskedFor.add(time.raw)
        inner.sleepUntil(Nanos(time.raw - moved))
    }
}

private class Held(
    name: String,
    private val whenEnding: () -> Unit,
    private val stays: Boolean,
) : Owned {
    override val at: Where.Link = Where.Link(name)
    override val onThrow: OnThrow = OnThrow.Cut

    override suspend fun endGracefully(
        by: ScopeEnd,
        within: Duration,
    ): ShutdownReport {
        whenEnding()
        if (stays) awaitCancellation()
        return ShutdownReport.Clean.Confirmed
    }

    override suspend fun endImmediately(
        by: ScopeEnd,
        why: UnfinishedWhy,
    ): ShutdownReport = ShutdownReport.Clean.Confirmed
}

class DrainTurnPointInTimeTests {
    /**
     * Forced order: the first one's end is under way and the clock moves before the drain looks for the second one's turn. The
     * turn is the point in time `began + spread / 2`, waited for as that, however the clock moved between two looks at it.
     * (A duration made from one look and armed at the next waited for the move on top.)
     */
    @Test
    fun aTurnWaitsForItsPointInTimeNotForADurationMadeFromALookAtAClockThatMoved() =
        runTest {
            val virtual = testScheduler.virtualClocks()
            val clock = MovingClock(virtual.monotonic, jump = 10.seconds)
            val spread = 100.seconds
            var asked = -1
            val app = CoroutineScope(SupervisorJob())
            val owner = ConnectionScope(app, testConfig().withClocks(Clocks(clock, virtual.wall)))
            val first =
                Held(
                    "first",
                    whenEnding = {
                        asked = clock.waitsAskedFor.size
                        clock.moveAfterNextRead()
                    },
                    stays = true,
                )
            assertTrue(owner.admit(first) != null)
            assertTrue(owner.admit(Held("second", whenEnding = {}, stays = false)) != null)
            val began = clock.now().raw
            val draining = async { owner.drain(spread, Shutdown.Graceful(5.seconds)) }
            runCurrent()
            assertTrue(asked >= 0, "the first one's end did not start")
            assertEquals(began + spread.inWholeNanoseconds / 2, clock.waitsAskedFor[asked], "the second one's turn")
            advanceUntilIdle()
            draining.await()
            app.coroutineContext[Job]?.cancel()
        }
}
