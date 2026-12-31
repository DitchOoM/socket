package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Every buffer it hands out, and whether each was freed. */
private class CountingFactory : BufferFactory {
    val outstanding = mutableSetOf<Counted>()
    var allocated = 0
    override val allocatesNativeMemory: Boolean = false

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        allocated++
        return Counted(BufferFactory.managed().allocate(size, byteOrder), this).also { outstanding += it }
    }

    @Suppress("NoByteArrayInProd")
    override fun wrap(
        array: ByteArray,
        byteOrder: ByteOrder,
    ): PlatformBuffer = throw UnsupportedOperationException("the carrier never wraps arrays")

    class Counted(
        val inner: PlatformBuffer,
        val owner: CountingFactory,
    ) : PlatformBuffer by inner,
        BufferWrapper {
        override fun wrapped(): PlatformBuffer = inner

        override fun freeNativeMemory() {
            check(owner.outstanding.remove(this)) { "freed twice" }
            inner.freeNativeMemory()
        }
    }
}

/** Keeps every message past its call and holds the slices for the test to release. */
private class Keeper : Machine {
    val kept = mutableListOf<ByteSegments>()
    var ended: Failure? = null

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        if (mark == Mark.EndOfMessage && input.bytes.hasRemaining()) kept += input.keep(input.bytes.remaining())
        return if (mark == Mark.EndOfMessage) Want.More else Want.atLeast((input.bytes.remaining() + 1).bytes)
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next = Next.Idle

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) {
        ended = end
    }
}

class WsLeakTest {
    /**
     * B1: the old client never released its pooled read buffers at close (+524 KiB per connection). Every buffer this
     * carrier allocates is freed once the connection has ended and the machine above released what it kept, even when
     * that release comes after the end.
     */
    @Test
    fun b1EveryBufferIsFreedAfterTheEnd() {
        repeat(3) { round ->
            val factory = CountingFactory()
            val keeper = Keeper()
            val request = WsRequest("example.com", "/").withCompression(PerMessageDeflate.Default)
            val carrier =
                WsCarrier(
                    keeper,
                    request,
                    WsCloseCode.Decoder,
                    Limits.Default.maxMessageBytes.inWholeBytes,
                    1L shl 24,
                    factory,
                    SeededRandomSource(round),
                    com.ditchoom.sansio.LaneWake { },
                )
            val h = MachineHarness(carrier, VirtualClock(), 1 shl 20, 1 shl 20)
            h.room(1 shl 20)
            h.feed(switching(h.written(), "Sec-WebSocket-Extensions: permessage-deflate\r\n"))
            h.room(1 shl 20)
            // Fragmented plain and compressed messages: both go through the carrier's own bytes and its kept pool.
            h.feed(serverFrame(2, ByteArray(3000) { 1 }, fin = false).buffer())
            h.feed(serverFrame(0, ByteArray(70_000) { 2 }).buffer())
            val z = context(BufferFactory.managed()) { newDeflater(6, 15) }
            val out = Growable(BufferFactory.managed(), 1024, Long.MAX_VALUE)
            z.deflate(ByteArray(200_000) { (it % 7).toByte() }.buffer(), out, flush = true)
            h.feed(serverFrame(2, ByteArray(out.writeAt - 4) { out.buffer[it] }, rsv1 = true).buffer())
            z.close()
            assertEquals(2, keeper.kept.size)
            keeper.kept.removeAt(0).close()
            h.lose()
            assertTrue(keeper.ended != null)
            // Released after the end: freed then, not parked on a pool nobody pops.
            keeper.kept.forEach { it.close() }
            assertTrue(factory.allocated > 0)
            assertEquals(
                0,
                factory.outstanding.size,
                "round $round: ${factory.outstanding.size} of ${factory.allocated} buffers never freed: ${factory.outstanding.map {
                    it.inner.capacity
                }}",
            )
        }
    }
}
