package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.RequestEvents
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import kotlin.test.Test
import kotlin.test.assertEquals

/** The idle header-block buffer is kept across blocks even when the factory rounds capacities up: nothing is freed and allocated for each. */
class BlockSettleTest {
    private class Rounding(
        private val inner: BufferFactory,
    ) : BufferFactory {
        val sizes = ArrayList<Long>()

        override val allocatesNativeMemory: Boolean get() = inner.allocatesNativeMemory

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            sizes.add(size.inWholeBytes)
            val rounded = (size.inWholeBytes + 4095) / 4096 * 4096
            return inner.allocate(rounded.bytes, byteOrder)
        }

        override fun wrap(
            array: ByteArray,
            byteOrder: ByteOrder,
        ): PlatformBuffer = inner.wrap(array, byteOrder)
    }

    // A GET whose block is in a HEADERS and a CONTINUATION: the block is held in the link's own buffer between the two (a single frame is decoded in place).
    private fun split(stream: Int): ByteArray =
        frame(HEADERS, END_STREAM, stream, getBlock.copyOfRange(0, 3)) +
            frame(CONTINUATION, END_HEADERS, stream, getBlock.copyOfRange(3, getBlock.size))

    @Test
    fun everyBlockOnAFactoryThatRoundsUpKeepsTheIdleBuffer() {
        val factory = Rounding(BufferFactory.managed())
        lateinit var server: H2Server
        server =
            H2Server(H2ServerSettings.Default, HttpServerOptions.Default, factory, com.ditchoom.http.HttpWatch.Off) { _, stream ->
                object : RequestEvents {
                    override fun piece(content: ByteSegments) = content.close()

                    override fun contentEnded(
                        end: End,
                        trailers: Fields,
                    ) = Unit

                    override fun ended(end: End) = server.handlerReturned(stream)
                }
            }
        val h = MachineHarness(server, VirtualClock(), 1 shl 20, 1 shl 20)
        h.room(1 shl 20)
        h.feed(buffer(clientHello))
        h.feed(buffer(split(1)))
        val base = server.link.blockBase.toLong()
        val before = factory.sizes.count { it == base }
        for (k in 1 until 40) h.feed(buffer(split(2 * k + 1)))
        assertEquals(before, factory.sizes.count { it == base }, "an idle block buffer was allocated again for blocks that fit it")
    }
}
