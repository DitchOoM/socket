package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.write
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * The memory a builder write (`write { }`) is made in comes from the connection's own factory, through a staging of the
 * connection: when that factory is not a pool, the staging keeps the runs it was given back in a pool of its own, and gives them to
 * the factory when the connection ends. A connection that ended with them still idle in it would hold them for good.
 */
class StagingEndsWithConnectionTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aBuilderWriteOnAPlainFactoryLeavesNothingOutOnceTheConnectionEnded() =
        recordedBlocking {
            skipOnMissingNativeLib(StagingEndsWithConnectionTests::class) {
                withCoreServer(realClock, onConnection = { }) { server ->
                    val factory = FreeCountingFactory(BufferFactory.Default, setOf(FreeCountingFactory.Site.Staged))
                    val connection = connectCore(realClock, server.port, loops = loops, factory = factory).connection.public()
                    val send = connection.open().getOrElse { fail("no stream was opened: $it") }.send
                    send.write { writeByte(1) }.orReturn { fail("not sent: $it") }
                    assertTrue(factory.edgeBuffers().isNotEmpty(), "the write took its run from the connection's factory")
                    connection.abort(QuicAppErrorCode(0))
                    connection.awaitEnd()
                    assertEquals(emptyList(), factory.unfreedOnceTheLaneEnded().map { it.toString() }, "runs still out after the end")
                }
            }
        }
}
