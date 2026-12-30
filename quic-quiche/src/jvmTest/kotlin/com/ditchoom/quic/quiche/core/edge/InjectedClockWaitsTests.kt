@file:OptIn(InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.leakkit.leaked
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.trace.TraceSink
import com.ditchoom.transport.HostResolver
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.ResolveFailure
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A connect's waits are counted on the clock its deadline reads, not on the machine's: with a clock that moves only when
 * told, a wait ends exactly when that clock passes its bound however much real time passes, and not before. Each test
 * starts its caller to its first suspension, so the wait is armed before the clock moves, and asserts it is armed on the
 * caller's clock.
 */
class InjectedClockWaitsTests {
    @Test
    fun aTraceFactoryThatBlocksIsWaitedForOnTheConnectsClock(): Unit =
        recordedBlocking {
            val clock = HandClock()
            val factoryReturns = CountDownLatch(1)
            val options =
                QuicClientOptions.Default.withTrace(
                    Tracing.Captured(QuicTraceCapture.perConnection { factoryReturns.await().let { TraceSink { } } }),
                )
            try {
                val answered = CompletableDeferred<Kept<*>>()
                launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                    answered.complete(
                        traceCaptureWithin(options, ConnectDeadline.after(1.hours, clock.clocks())),
                    )
                }
                assertEquals(1, clock.sleeping(), "step Armed: the wait for the factory sleeps on the connect's clock")
                assertFalse(answered.isCompleted, "step Armed: the clock has not moved")
                clock.advance(1.hours)
                assertIs<Kept.Late>(
                    withTimeout(HANG_GUARD) { answered.await() },
                    "step Passed: the factory was not waited for past the bound",
                )
            } finally {
                factoryReturns.countDown()
            }
        }

    @Test
    fun aNameThatNeverResolvesIsWaitedForOnTheConnectsClockAndIsTimedOut(): Unit =
        recordedBlocking {
            val clock = HandClock()
            val transport = TransportConfig.Default.leaked().withNameResolution(NameResolution.Via(HostResolver { awaitCancellation() }))
            val answered = CompletableDeferred<TransportFailure>()
            launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                answered.complete(
                    assertFailsWith<TransportException> {
                        connectOnTheCore(
                            Dial.HostPort(Host("never.resolves.test"), Port(443)),
                            coreTestOptions,
                            transport,
                            ConnectDeadline.after(1.hours, clock.clocks()),
                            BufferPool.io,
                            loops = realClock.loops,
                        )
                    }.failure,
                )
            }
            assertEquals(1, clock.sleeping(), "step Armed: the wait for the name sleeps on the connect's clock")
            assertFalse(answered.isCompleted, "step Armed: the clock has not moved")
            clock.advance(1.hours)
            assertEquals(
                TransportFailure.UnknownHost.ResolveFailed(Host("never.resolves.test") as Host.Name, ResolveFailure.TimedOut),
                withTimeout(HANG_GUARD) { answered.await() },
                "step Passed: the connect's answer",
            )
        }

    @Test
    fun aCallWaitingForTheSenderIsWaitedForOnTheConnectsClock(): Unit =
        recordedBlocking {
            val clock = HandClock()
            val gate = SenderGate(clock.clocks())
            assertEquals(SenderClaim.Taken, gate.claim(), "step Held: another call holds the sender")
            val answered = CompletableDeferred<Boolean>()
            launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { answered.complete(gate.standInLine(Deadline.Within(1.hours))) }
            assertEquals(1, clock.sleeping(), "step Armed: the wait for the sender sleeps on the connect's clock")
            assertFalse(answered.isCompleted, "step Armed: the clock has not moved")
            clock.advance(1.hours)
            assertFalse(withTimeout(HANG_GUARD) { answered.await() }, "step Passed: the call's deadline passed before its turn")
            gate.release()
        }

    private companion object {
        val HANG_GUARD = 20.seconds
    }
}
