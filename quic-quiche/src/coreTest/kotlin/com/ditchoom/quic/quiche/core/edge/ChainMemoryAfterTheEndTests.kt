@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.NativeMemoryAccess
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.buffer.pool.segmentsRunSlice
import com.ditchoom.io.chunk.Staging
import com.ditchoom.io.write
import com.ditchoom.quic.Gone
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The runs of a write built in a connection's own pool go back to its factory when the connection ends first, whoever gives the last of them
 * back: the write itself, or the queue that took a run of it without a copy. The pool would keep them for good.
 */
class ChainMemoryAfterTheEndTests {
    /**
     * A plain factory of native memory, so the connection makes a pool of its own over it; [out] are the buffers made while [counting] and
     * not freed. The default factory's buffers have no address on Linux native.
     */
    private class CountingFactory(
        private val memory: BufferFactory = BufferFactory.deterministic(),
    ) : BufferFactory by memory {
        var counting = false
        var made = 0
        var out = 0

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            val buffer = memory.allocate(size, byteOrder)
            if (!counting) return buffer
            made++
            out++
            return object : PlatformBuffer by buffer, NativeMemoryAccess by buffer.nativeMemoryAccess!! {
                override fun freeNativeMemory() {
                    out--
                    buffer.freeNativeMemory()
                }
            }
        }
    }

    @Test
    fun aWriteThatIsLeftAfterTheConnectionEndedGivesItsRunsBack() {
        val memory = CountingFactory()
        val options =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(QuicCertificateCheck.Skipped)
        VirtualPair.with(options, clientFactory = memory) { pair ->
            pair.accept()
            val connection = pair.client.connection
            val stream = CoreSendStream(connection, connection.halves.openSendOnly(), connection.codes)
            val sent =
                stream.write {
                    memory.counting = true
                    repeat(LONGS) { writeLong(1L) }
                    memory.counting = false
                    launch { connection.close(QuicError.NoError) }
                    pair.runFor(30.seconds)
                }
            assertTrue(sent.fold({ false }, { true }), "the connection ended before the message was sent")
            assertTrue(memory.made > 1, "the message has several runs")
            assertEquals(0, memory.out, "runs of ${memory.made} still out")
        }
    }

    @Test
    fun aRunTheQueueGivesBackAfterTheWriteLeftIsNotKept() {
        val memory = CountingFactory().also { it.counting = true }
        val staging = Staging(memory)
        val host = TestOutboxHost(bufferFactory = memory, built = staging)
        val outbox = StreamOutbox(host, QuicStreamId(0), SenderGate(HandClock().clocks()))
        val chain = outbox.chain()
        repeat(LONGS) { chain.writeLong(1L) }
        val segments: ByteSegments = byteSegmentsOf(chain.sealHandle())
        assertSame(Queued.All, outbox.adopt(segmentsRunSlice(handleOf(segments), 0, 0, 8)))
        staging.close()
        segments.close()
        outbox.chainDone()
        assertEquals(1, memory.out, "the queue holds one run")
        outbox.over(Gone.Finished)
        assertEquals(0, memory.out)
    }

    private companion object {
        /** 256 KiB. */
        const val LONGS = 32 * 1024
    }
}
