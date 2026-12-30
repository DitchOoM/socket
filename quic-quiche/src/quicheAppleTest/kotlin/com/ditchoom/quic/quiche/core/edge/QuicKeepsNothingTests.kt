package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.writeFully
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.sched.HandlerOutbox
import com.ditchoom.quic.quiche.core.sched.HandlerPool
import com.ditchoom.quic.quiche.core.sched.HandlerThreads
import com.ditchoom.quic.quiche.core.sched.LaneName
import com.ditchoom.quic.quiche.core.sched.testContained
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.StillClock
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.HandedToObjectiveC
import com.ditchoom.testshared.growthOf
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.Cost)

/** QUIC's threads live as long as the process: what they do leaves nothing alive once it is over. */
class QuicKeepsNothingTests {
    /** A client on Network.framework and a server on a socket, each on a loop thread, and the threads their handlers run on. */
    @Test
    fun anEchoKeepsNothing() =
        recordedBlocking {
            val loops = LoopSet(1, clock = realClock, stack = testNetStack)
            withCoreEchoServer(realClock, options = neverIdle.forServer()) { server ->
                val client = connectCore(realClock, server.port, loops = loops, options = neverIdle)
                val stream = client.connection.openStream()
                val out = BufferPool.io.allocate(PAYLOAD.bytes)
                val growth =
                    growthOf(ECHOES) { echoes ->
                        repeat(echoes) {
                            out.resetForWrite()
                            out.position(PAYLOAD)
                            out.resetForRead()
                            stream.writeFully(out, 10.seconds)
                            var got = 0
                            while (got < PAYLOAD) {
                                if (stream.read(10.seconds) { got += it.remaining() } !is ScopedReadResult.Data<*>) break
                            }
                        }
                    }
                println("[quic] an echo: $growth")
                assertTrue(growth.nothingKept, "an echo: $growth")
                client.connection.close(QuicError.NoError)
            }
            loops.close()
        }

    /** A pool's thread parks between its turns and ends with the pool. */
    @Test
    fun whatAHandlersStepHandedToObjectiveCIsGoneOnceItsTurnIsOver() =
        recordedBlocking {
            val pool = HandlerPool(HandlerThreads.Own(1), "lets-go", ::testContained, clock = StillClock)
            val handed = HandedToObjectiveC()
            pool.enter()
            withContext(pool.lane(HandlerOutbox(), LaneName("c0"))) { handed.handOver() }
            assertTrue(handed.goes(), "kept by the pool's thread")
            pool.leave()
            pool.stop()
        }

    private companion object {
        /** Between two windows the connection is quiet for as long as the memory takes to settle, up to 200 readings with two collections each. */
        val neverIdle = coreTestOptions.withIdleTimeout(IdleTimeout.Never)

        const val PAYLOAD = 1_024
        const val ECHOES = 4_000
    }
}
