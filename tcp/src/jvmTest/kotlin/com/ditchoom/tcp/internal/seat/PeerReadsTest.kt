package com.ditchoom.tcp.internal.seat

import java.nio.ByteBuffer
import java.nio.channels.ReadableByteChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The peer of a write test takes a whole burst, however late its bytes arrive. */
class PeerReadsTest {
    /** Bytes that arrive in [arrivals], one entry per read; 0 is a read that found nothing yet. After the last the stream ends. */
    private class Arriving(
        vararg arrivals: Int,
    ) : ReadableByteChannel {
        private val left = ArrayDeque(arrivals.toList())
        val unread: Int get() = left.sum()

        override fun read(into: ByteBuffer): Int {
            val next = left.removeFirstOrNull() ?: return -1
            val taken = minOf(next, into.remaining())
            if (taken < next) left.addFirst(next - taken)
            into.position(into.position() + taken)
            return taken
        }

        override fun isOpen() = true

        override fun close() = Unit
    }

    @Test
    fun aBurstThatArrivesLateIsTakenWhole() {
        val peer = Arriving(0, 1448, 0, 0, 4952)
        peer.takeExactly(6400, ByteBuffer.allocate(25_600))
        assertEquals(0, peer.unread, "bytes left for the window to fill with")
    }

    @Test
    fun theNextBurstIsNotTaken() {
        val peer = Arriving(6400, 6400)
        peer.takeExactly(6400, ByteBuffer.allocate(25_600))
        assertEquals(6400, peer.unread)
    }

    @Test
    fun anEndBeforeTheWholeBurstFails() {
        assertFailsWith<IllegalStateException> { Arriving(1448).takeExactly(6400, ByteBuffer.allocate(25_600)) }
    }
}
