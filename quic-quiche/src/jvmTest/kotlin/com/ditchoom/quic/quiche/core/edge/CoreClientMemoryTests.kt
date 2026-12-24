package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.writeFully
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.loop.LoopPlacing
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.Cost)

/**
 * The native memory an idle client connection holds from its factory, as the factory sized it: a pool's rounding counts.
 * A loop's own memory, which its connections share, is taken by one connection per loop first and not counted. On
 * Android a direct buffer lives on the Java heap, so this decides how many connections a process holds.
 */
class CoreClientMemoryTests {
    /** Spread: each of the first connections starts a loop of its own. Darwin's dense placement fills one loop until it is busy. */
    private val loops = LoopSet(LOOPS, clock = realClock, stack = testNetStack, placing = LoopPlacing.Spread)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun anIdleClientConnectionHoldsUnderItsBudgetOfNativeMemory() =
        recordedBlocking {
            withCoreEchoServer(realClock) { server ->
                val factory = FreeCountingFactory(BufferPool.io, setOf(FreeCountingFactory.Site.Core))
                val counted = ReadsCounted(factory)
                val clients = ArrayList<CoreClient>()
                try {
                    repeat(LOOPS) { clients += connectedAndEchoed(server.port, counted) }
                    settle(clients, counted)
                    assertEquals(
                        LOOPS,
                        loops.countsOfStarted().size,
                        "every loop is started before the count, or the loop a later connection starts counts as its memory",
                    )
                    val before = factory.heldBytes()
                    val beforeByPlace = factory.heldByPlace()
                    repeat(CONNECTIONS) { clients += connectedAndEchoed(server.port, counted) }
                    settle(clients, counted)
                    val perConnection = (factory.heldBytes() - before) / CONNECTIONS
                    val inventory =
                        factory
                            .heldByPlace()
                            .map { (place, bytes) -> place to (bytes - beforeByPlace.getOrElse(place) { 0L }) / CONNECTIONS }
                            .filter { it.second > 0 }
                            .sortedByDescending { it.second }
                            .joinToString("\n") { "  ${it.second} B ${it.first}" }
                    println("[core client memory] $perConnection B per idle connection\n$inventory")
                    assertTrue(
                        perConnection < BUDGET,
                        "an idle client connection holds $perConnection B of native memory (budget $BUDGET B):\n$inventory",
                    )
                } finally {
                    clients.forEach { it.connection.close(QuicError.NoError) }
                }
            }
        }

    /** A connection that has carried one echo, so its stream and send paths have run. */
    private suspend fun connectedAndEchoed(
        port: Int,
        factory: BufferFactory,
    ): CoreClient {
        val client = connectCore(realClock, port, loops = loops, factory = factory)
        val stream = client.connection.openStream()
        val payload =
            BufferFactory.Default.allocate(PAYLOAD.bytes).apply {
                repeat(PAYLOAD) { writeByte(it.toByte()) }
                resetForRead()
            }
        stream.writeFully(payload, 10.seconds)
        var received = 0
        while (received < PAYLOAD) {
            if (stream.read(10.seconds) {
                    received += it.remaining()
                    it.position(it.limit())
                } !is ScopedReadResult.Data<*>
            ) {
                break
            }
        }
        return client
    }

    /**
     * The session ticket arrives after the echo and the memory it takes is the connection's: each client says when it has it, by
     * its own ticket state. And the connections are idle: their read buffers went back to [factory]. The timeout is the test's hang
     * guard, never a pace.
     */
    private suspend fun settle(
        clients: List<CoreClient>,
        factory: ReadsCounted,
    ) {
        withTimeout(HANG_GUARD) {
            clients.forEach { client -> client.connection.sessionTicket.first { it is QuicSessionTicketState.Issued } }
            factory.reads.first { it == 0 }
        }
    }

    /** [real], which also tells how many read buffers are out. */
    private class ReadsCounted(
        private val real: BufferFactory,
    ) : BufferFactory by real {
        val reads = MutableStateFlow(0)

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            val buffer = real.allocate(size, byteOrder)
            if (size != LentBytes.ROOM.bytes) return buffer
            reads.update { it + 1 }
            return Counted(buffer) { reads.update { it - 1 } }
        }
    }

    private class Counted(
        private val real: PlatformBuffer,
        private val freed: () -> Unit,
    ) : PlatformBuffer by real,
        BufferWrapper {
        override fun wrapped(): PlatformBuffer = real

        override fun freeNativeMemory() {
            real.freeNativeMemory()
            freed()
        }
    }

    private companion object {
        const val LOOPS = 2
        const val CONNECTIONS = 16
        const val BUDGET = 64L * 1_024
        const val PAYLOAD = 64
        val HANG_GUARD = 30.seconds
    }
}
