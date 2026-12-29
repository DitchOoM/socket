package com.ditchoom.http.h3.webtransport

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.h3.DatagramQueueBound
import com.ditchoom.http.h3.DatagramQueueBoundOf
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A queued session's slot ring: oldest overwritten and counted, a slot under a reader never overwritten, memory freed
 * only once nobody is inside. The interleavings are forced: the producer and the close run inside the reader's block.
 */
class WebTransportDatagramRingTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private fun SessionDatagramRing.offered(datagram: ReadBuffer): RingOffer = offer(datagram, SENDER)

    private fun ring(bound: Int): SessionDatagramRing =
        SessionDatagramRing((DatagramQueueBound.of(bound) as DatagramQueueBoundOf.Made).bound, FixtureBuffers)

    private fun datagram(
        value: Int,
        length: Int = 3,
    ): ReadBuffer {
        val buffer = FixtureBuffers.allocate(length.bytes)
        repeat(length) { buffer.writeByte(value.toByte()) }
        buffer.resetForRead()
        return buffer
    }

    private fun bytes(buffer: ReadBuffer): List<Byte> = List(buffer.remaining()) { buffer.get(buffer.position() + it) }

    private sealed interface Took {
        class Datagram(
            val bytes: List<Byte>,
        ) : Took

        data object Empty : Took

        data object Closed : Took
    }

    private fun SessionDatagramRing.takeOne(): Took =
        take({ datagram, _ -> Took.Datagram(bytes(datagram)) }, { Took.Empty }, { Took.Closed })

    private fun Took.value(): Byte = (this as Took.Datagram).bytes.first()

    @Test
    fun aFullRingOverwritesItsOldestAndCountsIt() {
        val ring = ring(2)
        for (n in 1..3) assertEquals(RingOffer.Queued, ring.offered(datagram(n)))
        assertEquals(1, ring.dropped)
        assertEquals(listOf<Byte>(2, 3), listOf(ring.takeOne().value(), ring.takeOne().value()))
        assertEquals(Took.Empty, ring.takeOne())
    }

    @Test
    fun aReaderStillInItsBlockKeepsItsSlotAndTheNewestIsDroppedInstead() {
        val ring = ring(2)
        ring.offered(datagram(1))
        ring.offered(datagram(2))
        val seen =
            ring.take({ lent, _ ->
                // A whole ring of arrivals while the block runs: position 2 needs the slot this block reads.
                assertEquals(RingOffer.DroppedNewest, ring.offered(datagram(3)))
                bytes(lent)
            }, { fail() }, { fail() })
        assertEquals(listOf<Byte>(1, 1, 1), seen, "the reader's bytes were not overwritten")
        assertEquals(1, ring.dropped)
        assertEquals(2.toByte(), ring.takeOne().value())
        assertEquals(RingOffer.Queued, ring.offered(datagram(4)), "the slot is the producer's once the block returned")
        assertEquals(4.toByte(), ring.takeOne().value())
    }

    @Test
    fun aRingWithRoomQueuesBesideAReaderInItsBlock() {
        val ring = ring(3)
        ring.offered(datagram(1))
        ring.take({ _, _ ->
            assertEquals(RingOffer.Queued, ring.offered(datagram(2)))
            assertEquals(RingOffer.Queued, ring.offered(datagram(3)))
            assertEquals(RingOffer.DroppedNewest, ring.offered(datagram(4)))
        }, { fail() }, { fail() })
        assertEquals(listOf<Byte>(2, 3), listOf(ring.takeOne().value(), ring.takeOne().value()))
        assertEquals(1, ring.dropped)
    }

    @Test
    fun aCloseDuringAReadersBlockFreesTheMemoryOnlyAfterTheBlock() {
        val ring = ring(2)
        ring.offered(datagram(7))
        val seen =
            ring.take({ lent, _ ->
                ring.close()
                assertFalse(ring.isFreed, "freed under the reader")
                bytes(lent)
            }, { fail() }, { fail() })
        assertEquals(listOf<Byte>(7, 7, 7), seen)
        assertTrue(ring.isFreed)
        assertEquals(RingOffer.Closed, ring.offered(datagram(8)))
        assertEquals(Took.Closed, ring.takeOne())
    }

    @Test
    fun aCloseOfAnIdleOrNeverUsedRingFreesAtOnceAndOnlyOnce() {
        val used = ring(2)
        used.offered(datagram(1))
        used.close()
        assertTrue(used.isFreed)
        used.close()
        val unused = ring(2)
        unused.close()
        assertTrue(unused.isFreed)
        assertEquals(Took.Closed, unused.takeOne())
    }

    @Test
    fun aSlotIsMadeLargerForALargerDatagramAndKeepsEveryByte() {
        val ring = ring(1)
        ring.offered(datagram(1, length = 10))
        assertEquals(10, (ring.takeOne() as Took.Datagram).bytes.size)
        ring.offered(datagram(2, length = 1_500))
        val large = ring.takeOne() as Took.Datagram
        assertEquals(List(1_500) { 2.toByte() }, large.bytes)
        ring.offered(datagram(3, length = 0))
        assertEquals(emptyList(), (ring.takeOne() as Took.Datagram).bytes)
    }

    @Test
    fun aParkedReaderIsWokenByAnArrivalAndByTheClose() =
        recordedTest {
            val ring = ring(2)
            val arrival = async { ring.awaitArrival() }
            advanceUntilIdle()
            assertFalse(arrival.isCompleted)
            ring.offered(datagram(1))
            arrival.await()
            assertEquals(1.toByte(), ring.takeOne().value())

            val closing = async { ring.awaitArrival() }
            advanceUntilIdle()
            assertFalse(closing.isCompleted)
            ring.close()
            closing.await()
            assertEquals(Took.Closed, ring.takeOne())
        }

    private fun fail(): Nothing = throw AssertionError("not the answer expected")
}

/** Whose the datagrams of these tests are. */
internal val SENDER = SocketAddress(IpAddress("192.0.2.6"), Port(443))
