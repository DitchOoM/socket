package com.ditchoom.tcp.internal.seat

import com.ditchoom.tcp.TcpConfig
import com.ditchoom.buffer.bytes
import com.ditchoom.tcp.ReadBufferSource
import com.ditchoom.transport.TransportConfig
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A seat's read takes its buffer from [sharedSeatReads] when the channel has bytes and the reader gives it back. Sharing
 * the pool across connections costs the steady read path no byte more than the pool of its own each connection had:
 * both cost the buffer library's pool one stack node per give-back (32 B under C2, 72 B under C1), which is the pool's,
 * not this change's. The C1 lane runs it again with C2 off.
 */
class SharedSeatReadsAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    @Test
    fun aSharedReadBufferCostsWhatAConnectionsOwnPoolDid() {
        val own = ReadBufferSource(TcpConfig.client(TransportConfig.Default))
        val shared = bytesPerRound(sharedSeatReads)
        val perConnection = bytesPerRound(own)
        assertEquals(perConnection, shared, "bytes per $TAKES takes, shared vs a connection's own pool")
    }

    private fun bytesPerRound(source: ReadBufferSource): Long {
        val size =
            TransportConfig.Default.io.readBufferSize
                .toIntClamped()
        val id = Thread.currentThread().threadId()
        repeat(WARM_UP) { round(source, size) }
        return List(ROUNDS) {
            val before = threads.getThreadAllocatedBytes(id)
            round(source, size)
            threads.getThreadAllocatedBytes(id) - before
        }.min()
    }

    private fun round(
        source: ReadBufferSource,
        size: Int,
    ) {
        repeat(TAKES) { source.acquire(size.bytes).freeNativeMemory() }
    }

    private companion object {
        const val WARM_UP = 20_000
        const val ROUNDS = 8
        const val TAKES = 1_000
    }
}
