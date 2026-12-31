@file:OptIn(
    ExperimentalCoroutinesApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)

package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.leakkit.leaked
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testkit.virtualClocks
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.testshared.longestRowOfReads
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration

/** Content that is here already is read with a turn for the others of the reader's thread, as in the other HTTP versions. */
class ContentTurnTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    @Test
    fun aReaderOfContentThatIsHereGivesItsThreadUp() =
        recordedTest {
            val total = 1000
            val config =
                TransportConfig.Default
                    .leaked()
                    .withClocks(testScheduler.virtualClocks())
                    .withWorkers(StandardTestDispatcher(testScheduler))
            val pool = BufferPool(threadingMode = ThreadingMode.MultiThreaded, factory = FixtureBuffers)
            val peer = TimedPeer(testScheduler, listOf(Duration.ZERO to H3Wire.data("x".repeat(total))))
            val message =
                H3MessageReader(
                    Http3StreamReader(h3StreamOf(FakeReceive(3, peer, clock = config.clock), pool, config), StreamFrames.Message),
                    Duration.INFINITE,
                    { throw AssertionError("no field section was sent") },
                    BodyBound.Unbounded,
                    Http3FrameContext.REQUEST_BODY,
                    {},
                    BufferFactory.managed(),
                )
            val longest = message.body.longestRowOfReads(total)
            assertTrue(longest <= 64, "$longest reads in a row with no turn for the others")
        }
}
