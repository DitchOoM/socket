package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.Scheme
import com.ditchoom.sansio.testkit.MachineHarness
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Everything a connection's machine took from the connection's buffer factory (its HPACK tables, its blocks) goes back to it when the
 * link ends. The factory here counts what is out: on wasm, and with a pooled factory anywhere, a table that was not given back is memory
 * that never returns.
 */
class ReleaseOnEndTest {
    private class OutFactory(
        private val real: BufferFactory = BufferFactory.managed(),
    ) : BufferFactory {
        var out = 0
            private set

        override val allocatesNativeMemory: Boolean get() = real.allocatesNativeMemory

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            out++
            return Counted(real.allocate(size, byteOrder))
        }

        override fun wrap(
            array: ByteArray,
            byteOrder: ByteOrder,
        ): PlatformBuffer = real.wrap(array, byteOrder)

        @OptIn(InternalBufferApi::class)
        private inner class Counted(
            private val inner: PlatformBuffer,
        ) : PlatformBuffer by inner,
            BufferWrapper {
            private var gone = false

            override fun wrapped(): PlatformBuffer = inner

            override fun freeNativeMemory() {
                if (gone) return
                gone = true
                out--
                inner.freeNativeMemory()
            }
        }
    }

    @Test
    fun aClientGivesItsMemoryBackWhenItsLinkEnds() {
        val factory = OutFactory()
        val client = H2Client(H2Settings.Default, Scheme.Http, factory)
        val h = MachineHarness(client)
        h.room(1 shl 16)
        h.lose()
        assertEquals(0, factory.out, "the client's tables and blocks were left out")
    }

    @Test
    fun aServerGivesItsMemoryBackWhenItsLinkEnds() {
        val factory = OutFactory()
        val server = H2Server(H2ServerSettings.Default, factory, HttpWatch.Off) { _, _ -> error("no request is sent") }
        val h = MachineHarness(server)
        h.room(1 shl 16)
        h.lose()
        assertEquals(0, factory.out, "the server's tables and blocks were left out")
    }
}
