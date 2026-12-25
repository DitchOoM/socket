package com.ditchoom.quic.quiche

import com.ditchoom.address.Host
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.buffer.pool.counting
import com.ditchoom.io.Deadline
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.edge.ConnectDeadline
import com.ditchoom.quic.quiche.core.edge.coreConnect
import com.ditchoom.quic.quiche.core.edge.coreTestOptions
import com.ditchoom.quic.quiche.core.edge.echoOver
import com.ditchoom.quic.quiche.core.edge.openStream
import com.ditchoom.quic.quiche.core.edge.withEchoServer
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A factory the caller composed from the buffer library's parts (a pool, a limit that is the size asked for, a counter)
 * carries a core connection's echoes, and the counter and the pool show the buffers coming back for reuse.
 */
class ComposedFactoryCoreEchoTests {
    @Test
    fun aCallerComposedFactoryCarriesEchoesAndItsBuffersAreReused() =
        recordedBlocking {
            skipOnMissingNativeLib(ComposedFactoryCoreEchoTests::class) {
                withEchoServer(realClock) { port ->
                    val pool =
                        BufferPool(
                            ThreadingMode.MultiThreaded,
                            maxPoolSize = 64,
                            defaultBufferSize = 2048.bytes,
                            factory = BufferFactory.Default,
                        )
                    val counted = ExactLimit(pool).counting()
                    val client =
                        coreConnect(
                            mismatch = MismatchResponse.Fail,
                            host = Host("127.0.0.1"),
                            port = port,
                            identity = Host("localhost"),
                            options = coreTestOptions,
                            factory = counted,
                            api = loadQuicheApi(),
                            deadline = ConnectDeadline.after(10.seconds, realClock.clocks),
                            readPolicy = Deadline.Within(10.seconds),
                            writePolicy = Deadline.Within(10.seconds),
                            loops = realClock.loops,
                        )
                    val stream = client.connection.openStream()
                    val payload = ByteArray(64) { it.toByte() }
                    val rounds = 200
                    repeat(rounds) { assertContentEquals(payload, echoOver(stream, payload)) }
                    client.connection.close(QuicError.NoError)
                    assertTrue(counted.allocationCount >= rounds, "one result buffer per echo at least: ${counted.allocationCount}")
                    val stats = pool.stats()
                    assertTrue(stats.poolHits >= rounds / 2, "the result buffers are reused: $stats")
                    assertEquals(stats.totalAllocations, stats.poolHits + stats.poolMisses)
                }
            }
        }
}

/** [pool]'s buffers with their `limit` at the size asked for: the pool's own start at their whole class. */
internal class ExactLimit(
    private val pool: BufferFactory,
) : BufferFactory {
    override val allocatesNativeMemory: Boolean get() = pool.allocatesNativeMemory

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer = pool.allocate(size.toIntClamped().bytes, byteOrder).also { it.setLimit(size.toIntClamped()) }

    override fun wrap(
        array: ByteArray,
        byteOrder: ByteOrder,
    ): PlatformBuffer = pool.wrap(array, byteOrder)
}
