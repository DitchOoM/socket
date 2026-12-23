@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.testkit

import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.droppableShot
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.OneShot
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Instant

/** The clocks of a test's virtual time: both read the [TestCoroutineScheduler], so a deadline passes exactly when the test advances it. */
fun TestCoroutineScheduler.virtualClocks(): Clocks = Clocks(VirtualMonotonic(this), VirtualWall(this))

private class VirtualMonotonic(
    private val scheduler: TestCoroutineScheduler,
) : Clock {
    override fun now(): Nanos = Nanos(scheduler.currentTime.milliseconds.inWholeNanoseconds)

    override suspend fun sleepUntil(time: Nanos) {
        val wait = time.raw - now().raw
        if (wait > 0) delay(wait.nanoseconds)
    }

    override fun wakeAt(
        time: Nanos,
        on: CoroutineContext,
        wake: LaneWake,
    ): OneShot =
        // The sleep is the scheduler's only on a dispatcher that it steps: a wake asked for on a real one would wait in real time.
        droppableShot(time, if (on[ContinuationInterceptor] is TestDispatcher) on else on + StandardTestDispatcher(scheduler), wake)
}

/** The wall clock at the epoch plus the test's virtual time. */
private class VirtualWall(
    private val scheduler: TestCoroutineScheduler,
) : kotlin.time.Clock {
    override fun now(): Instant = Instant.fromEpochMilliseconds(scheduler.currentTime)
}

/**
 * [base] on this test's time: the virtual clocks of its scheduler, and the dispatcher its scheduler steps for an owner's ending work.
 * The plain default ends an owner on a real thread; with a virtual link that thread would wake a connection's machine while the test
 * drives it, and the link refuses a second thread.
 */
fun TestScope.testConfig(base: TransportConfig = TransportConfig.Default): TransportConfig =
    base.withClocks(testScheduler.virtualClocks()).withEndWork(StandardTestDispatcher(testScheduler))

/**
 * An owner for a test with a virtual link (`VirtualTransport`, `MachineHarness`), ending its connections on the test's scheduler and
 * clocks ([testConfig]), so `owner.shutdown()` is driven by `runCurrent()` and `advanceTimeBy`, never by another thread:
 *
 * ```
 * @Test fun shutdownEndsTheConnection() = runTest {
 *     val owner = ownerOnTheTest()
 *     val connection = owner.connectHttp2(VirtualTransport(VirtualClock()), origin)
 *     val ending = async { owner.shutdown() }
 *     runCurrent()
 * }
 * ```
 */
fun TestScope.ownerOnTheTest(base: TransportConfig = TransportConfig.Default): ConnectionScope =
    ConnectionScope(CoroutineScope(SupervisorJob()), testConfig(base))
