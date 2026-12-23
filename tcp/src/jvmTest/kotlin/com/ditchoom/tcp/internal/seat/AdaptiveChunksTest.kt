package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.leakkit.leaked
import com.ditchoom.tcp.AdaptiveReadSize
import com.ditchoom.tcp.ReadBufferSource
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A seat's reads are given the room [AdaptiveReadSize] says: the 65 600 B message that was two reads is one once the room grew. */
@OptIn(InternalSocketApi::class)
class AdaptiveChunksTest {
    /** A peer with [pending] bytes written and not yet read; each read takes what fits, and records the room it had. */
    private class Peer : ChannelRead {
        var pending = 0
        val rooms = ArrayList<Int>()

        override fun read(into: PlatformBuffer): Int {
            rooms.add(into.remaining())
            val n = minOf(pending, into.remaining())
            repeat(n) { into.writeByte(1) }
            pending -= n
            return n
        }
    }

    private val sources = ArrayList<ReadBufferSource>()

    private fun source() = ReadBufferSource(TcpConfig.client(TransportConfig.Default.leaked())).also { sources += it }

    /** The pools these tests made give their idle buffers back to the factory: nothing is left held when a test ends. */
    @AfterTest
    fun closeSources() {
        sources.forEach { it.close() }
    }

    private fun readAll(
        chunks: ChannelChunks,
        source: RawChunks,
        peer: Peer,
        message: Int,
    ): Int {
        peer.pending = message
        var reads = 0
        while (peer.pending > 0) {
            source.giveBack(chunks.read() as PlatformBuffer)
            reads++
        }
        return reads
    }

    @Test
    fun aMessageOverTheFloorIsTwoReadsOnceThenOneOnceTheRoomGrew() {
        val peer = Peer()
        val source = RawChunks(source(), AdaptiveReadSize(64.KiB))
        val chunks = ChannelChunks(peer, source)
        assertEquals(2, readAll(chunks, source, peer, 65_600), "the first one splits: 65 536 B, then 64 B")
        assertEquals(1, readAll(chunks, source, peer, 65_600), "the room grew to 128 KiB, so the same message is one read")
        assertEquals(1, readAll(chunks, source, peer, 65_600))
        assertEquals(listOf(64.KiB, 128.KiB, 128.KiB, 128.KiB).map { it.inWholeBytes.toInt() }, peer.rooms, "room of each read")
    }

    @Test
    fun smallMessagesKeepTheFloorAndABurstDecaysBackToIt() {
        val peer = Peer()
        val source = RawChunks(source(), AdaptiveReadSize(64.KiB))
        val chunks = ChannelChunks(peer, source)
        repeat(3) { readAll(chunks, source, peer, 100) }
        assertEquals(setOf(64.KiB.inWholeBytes.toInt()), peer.rooms.toSet(), "small reads never grow the room")
        readAll(chunks, source, peer, 128 * 1024)
        repeat(5) { readAll(chunks, source, peer, 100) }
        assertEquals(64.KiB.inWholeBytes.toInt(), peer.rooms.last(), "four small reads after a burst: back at the floor")
        assertEquals(128.KiB.inWholeBytes.toInt(), peer.rooms[peer.rooms.size - 2], "the burst's room held until the fourth small read")
    }
}
