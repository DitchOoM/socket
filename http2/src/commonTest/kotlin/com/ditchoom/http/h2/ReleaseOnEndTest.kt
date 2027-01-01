package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.Scheme
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Observation
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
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
        val server =
            H2Server(H2ServerSettings.Default, HttpServerOptions.Default, factory, HttpWatch.Off) { _, _ -> error("no request is sent") }
        val h = MachineHarness(server)
        h.room(1 shl 16)
        h.lose()
        assertEquals(0, factory.out, "the server's tables and blocks were left out")
    }

    // An observer at Info is told the stream's target: the head made for that is the observation's own, and goes back as it is told.
    @Test
    fun aRequestsHeadMadeForAnObserverIsGivenBackWhenItIsTold() {
        val factory = OutFactory()
        val recorder = Recorder(1.MiB, WhenFull.DropOldest)
        val clock =
            object : Clock {
                var reads = 0L

                override fun now(): Nanos = Nanos(++reads)

                override suspend fun sleepUntil(time: Nanos) = Unit
            }
        val watch =
            HttpWatch.of(
                Watch.of(listOf(Observation.Kept(AllLayers.Info, recorder)), DrainStart { error("nothing is delivered live") }, clock),
                Where.Link("h2#1"),
            )
        val rig = ServerRig(watch = watch, memory = factory)
        val block = bytes(0x82, 0x86, 0x84, 0x01, 1) + ascii("h")
        rig.feed(headers(1, END_HEADERS or END_STREAM, block))
        assertEquals(listOf("request 1 GET /"), rig.log.take(1))
        rig.h.lose()
        assertEquals(0, factory.out, "the head made to tell the observer the target was left out")
    }
}
