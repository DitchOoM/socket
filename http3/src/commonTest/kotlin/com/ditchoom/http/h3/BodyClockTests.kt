@file:OptIn(
    ExperimentalCoroutinesApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.io.ExperimentalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)

package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.io.ChunkedReads
import com.ditchoom.leakkit.leaked
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testkit.virtualClocks
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertSame
import kotlin.time.Duration

/**
 * A message body measures its bounded reads on the connection's clock, the one its waits end on. A body made with the process's own clock
 * took the real time that passed between two of its reads off a wait that runs in a test's virtual time, and a wait of 10 s ended at
 * 9.998 s on Node (CI run 51832315917, H3ContentWaitTests).
 */
class BodyClockTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    @Test
    fun theBodyOfAMessageIsMeasuredOnTheConnectionsClock() =
        recordedTest {
            val config =
                TransportConfig.Default
                    .leaked()
                    .withClocks(testScheduler.virtualClocks())
                    .withWorkers(StandardTestDispatcher(testScheduler))
            val pool = BufferPool(threadingMode = ThreadingMode.MultiThreaded, factory = FixtureBuffers)
            val stream = h3StreamOf(FakeReceive(3, TimedPeer(testScheduler, emptyList()), clock = config.clock), pool, config)
            val message =
                H3MessageReader(
                    Http3StreamReader(stream, StreamFrames.Message),
                    Duration.INFINITE,
                    { throw AssertionError("no field section was sent") },
                    BodyBound.Unbounded,
                    Http3FrameContext.REQUEST_BODY,
                    {},
                    BufferFactory.managed(),
                )
            assertSame(config.clock, (message.body.scopedReads as ChunkedReads).clock)
        }
}
