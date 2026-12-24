package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.edge.CoreClient
import com.ditchoom.quic.quiche.core.edge.connectCore
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

private val realClock = RealClock(RealTime.Cost)

/**
 * What one idle established connection costs its server in memory from the server's factory. On Android a direct
 * buffer lives on the Java heap, and a 1,500-byte one in the small non-movable space, so per-connection buffers decide
 * how many connections a process holds (a thousand of them once filled that space).
 */
class CoreServerMemoryTests {
    private val loops = LoopSet(2, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    /** Counts the bytes it hands out. The default factory's memory is released by the collector, so frees are not seen. */
    private class CountingFactory : BufferFactory {
        private val made = AtomicLong()

        fun madeBytes(): Long = made.get()

        override val allocatesNativeMemory: Boolean get() = BufferFactory.Default.allocatesNativeMemory

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer = BufferFactory.Default.allocate(size, byteOrder).also { made.addAndGet(size.inWholeBytes) }

        override fun wrap(
            array: ByteArray,
            byteOrder: ByteOrder,
        ): PlatformBuffer = BufferFactory.Default.wrap(array, byteOrder)
    }

    @Test
    fun anEstablishedServerConnectionTakesAtMostOneKibibyteFromTheServersFactory() =
        recordedBlocking {
            val factory = CountingFactory()
            withCoreEchoServer(realClock, factory = factory) { server ->
                val before = factory.madeBytes()
                val clients = ArrayList<CoreClient>()
                try {
                    repeat(CONNECTIONS) { clients += connectCore(realClock, server.port, loops = loops) }
                    while (server.counts.accepted < CONNECTIONS) delay(10.milliseconds)
                    val perConnection = (factory.madeBytes() - before) / CONNECTIONS
                    assertTrue(perConnection <= MAX_BYTES, "an established server connection took $perConnection B from the factory")
                } finally {
                    clients.forEach { it.connection.close(QuicError.NoError) }
                }
            }
        }

    private companion object {
        const val CONNECTIONS = 32
        const val MAX_BYTES = 1_024L
    }
}
