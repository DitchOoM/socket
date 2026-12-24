package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.udp.ArrivedOn
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import kotlin.test.Test
import kotlin.test.assertEquals

/** The backlog holds its first chunk of slots from the start and takes more only while Initials wait past it. */
class InitialBacklogTests {
    private class CountingChunks(
        private val refuseAfter: Int = Int.MAX_VALUE,
    ) : () -> ChunkMade {
        var made = 0

        override fun invoke(): ChunkMade =
            if (made >= refuseAfter) {
                ChunkMade.Refused
            } else {
                made++
                ChunkMade.Made(nativeBytes(InitialBacklog.CHUNK_BYTES))
            }
    }

    private val datagram = nativeBytes(1500)

    private fun from(n: Int) = PathKey(4, 1000 + n, 0L, 0x7F000001L)

    /** The eight-byte id whose bytes are [n]'s. */
    private fun cid(n: Long) = CidRead().apply { set(n, 0L, 0L, 8) }

    private fun InitialBacklog.holdNumbered(n: Int): Held {
        datagram.putInt(0, n)
        return hold(cid(n.toLong()), datagram, 1200, from(n), ArrivedOn.Unreported, SocketTicket.FIRST)
    }

    private fun InitialBacklog.dropChecked(n: Int) {
        assertEquals(n, oldest().intAt(0), "held in order")
        assertEquals(1200, oldestLength())
        assertEquals(from(n), oldestFrom())
        dropOldest()
    }

    @Test
    fun aBacklogStartsWithOneChunkAndGrowsAChunkAtATimeWhileInitialsWait() {
        val chunks = CountingChunks()
        val backlog = InitialBacklog(capacity = 4 * InitialBacklog.SLOTS_PER_CHUNK, chunks)
        assertEquals(1, chunks.made, "one chunk from the start")
        repeat(InitialBacklog.SLOTS_PER_CHUNK) { assertEquals(Held.Yes, backlog.holdNumbered(it)) }
        assertEquals(1, chunks.made, "a full first chunk takes no second")
        assertEquals(Held.Yes, backlog.holdNumbered(InitialBacklog.SLOTS_PER_CHUNK))
        assertEquals(2, chunks.made, "the next Initial takes a second chunk")
        repeat(InitialBacklog.SLOTS_PER_CHUNK + 1) { backlog.dropChecked(it) }
        assertEquals(0, backlog.size)
    }

    @Test
    fun aChunkEmptiedIsReusedSoAWaveTheSizeOfTheLastTakesNoMore() {
        val chunks = CountingChunks()
        val backlog = InitialBacklog(capacity = 4 * InitialBacklog.SLOTS_PER_CHUNK, chunks)
        var n = 0
        repeat(5) {
            val wave = 2 * InitialBacklog.SLOTS_PER_CHUNK + 3
            val first = n
            repeat(wave) { assertEquals(Held.Yes, backlog.holdNumbered(n++)) }
            repeat(wave) { backlog.dropChecked(first + it) }
        }
        assertEquals(3, chunks.made, "the first wave's chunks carry every later wave")
    }

    @Test
    fun theBacklogIsFullAtItsCapacityOrWhenNoChunkCanBeMade() {
        val bounded = InitialBacklog(capacity = InitialBacklog.SLOTS_PER_CHUNK + 1, CountingChunks())
        repeat(InitialBacklog.SLOTS_PER_CHUNK + 1) { assertEquals(Held.Yes, bounded.holdNumbered(it)) }
        assertEquals(Held.Full, bounded.holdNumbered(-1), "past its capacity")

        val refused = InitialBacklog(capacity = 4 * InitialBacklog.SLOTS_PER_CHUNK, CountingChunks(refuseAfter = 1))
        repeat(InitialBacklog.SLOTS_PER_CHUNK) { assertEquals(Held.Yes, refused.holdNumbered(it)) }
        assertEquals(Held.Full, refused.holdNumbered(-1), "no chunk could be made")
        refused.dropChecked(0)
        assertEquals(Held.Full, refused.holdNumbered(-1), "a slot freed in the first chunk is behind the newest: still full")
        repeat(InitialBacklog.SLOTS_PER_CHUNK - 1) { refused.dropChecked(it + 1) }
        assertEquals(Held.Yes, refused.holdNumbered(7), "an emptied chunk starts over")
    }

    @Test
    fun aDatagramLargerThanASlotIsNotHeld() {
        val backlog = InitialBacklog(capacity = 8, CountingChunks())
        assertEquals(
            Held.Full,
            backlog.hold(cid(0), nativeBytes(2048), InitialBacklog.SLOT_BYTES + 1, from(0), ArrivedOn.Unreported, SocketTicket.FIRST),
        )
    }

    @Test
    fun eachHeldInitialKeepsTheSocketItArrivedOn() {
        val backlog = InitialBacklog(capacity = 8, CountingChunks())
        val on = SocketTicket.of(index = 5, generation = 3)
        backlog.hold(cid(0), datagram, 1200, from(0), ArrivedOn.Unreported, SocketTicket.FIRST)
        backlog.hold(cid(1), datagram, 1200, from(1), ArrivedOn.Unreported, on)
        assertEquals(SocketTicket.FIRST, backlog.oldestOn())
        backlog.dropOldest()
        assertEquals(on, backlog.oldestOn())
    }

    @Test
    fun aHeldInitialIsKnownByItsIdAndItsSenderWhicheverSocketItArrivedOn() {
        val backlog = InitialBacklog(capacity = 8, CountingChunks())
        backlog.hold(cid(7), datagram, 1200, from(0), ArrivedOn.Unreported, SocketTicket.FIRST)
        backlog.hold(cid(7), datagram, 1200, from(0), ArrivedOn.Unreported, SocketTicket.of(index = 5, generation = 3))
        backlog.hold(cid(7), datagram, 1200, from(1), ArrivedOn.Unreported, SocketTicket.FIRST)
        assertEquals(2, backlog.heldOf(cid(7), from(0)), "the same id from the same address, on either socket")
        assertEquals(1, backlog.heldOf(cid(7), from(1)), "the same id from another address is another client's")
        assertEquals(0, backlog.heldOf(cid(8), from(0)), "another id from the same address is another connection's")
    }

    @Test
    fun aHeldInitialIsNoLongerKnownOnceItLeftAndAWaveLeavesNothingBehind() {
        val backlog = InitialBacklog(capacity = 3 * InitialBacklog.SLOTS_PER_CHUNK, CountingChunks())
        repeat(2) {
            val wave = 2 * InitialBacklog.SLOTS_PER_CHUNK + 5
            for (n in 0 until wave) assertEquals(Held.Yes, backlog.holdNumbered(n))
            for (n in 0 until wave) assertEquals(1, backlog.heldOf(cid(n.toLong()), from(n)))
            for (n in 0 until wave) {
                backlog.dropChecked(n)
                assertEquals(0, backlog.heldOf(cid(n.toLong()), from(n)), "it left: started, or refused")
                if (n + 1 < wave) assertEquals(1, backlog.heldOf(cid(n + 1L), from(n + 1)), "the next one still waits")
            }
        }
    }

    @Test
    fun aWithdrawnInitialKeepsItsPlaceUntilItsTurnAndIsKnownNoLonger() {
        val backlog = InitialBacklog(capacity = 8, CountingChunks())
        repeat(2) {
            backlog.holdNumbered(0)
            backlog.hold(cid(7), datagram, 1200, from(1), ArrivedOn.Unreported, SocketTicket.FIRST)
            backlog.hold(cid(7), datagram, 1200, from(2), ArrivedOn.Unreported, SocketTicket.FIRST)
            backlog.withdraw(cid(7), from(1))
            backlog.withdraw(cid(7), from(1))
            assertEquals(3, backlog.size)
            assertEquals(0, backlog.heldOf(cid(7), from(1)))
            assertEquals(1, backlog.heldOf(cid(7), from(2)), "another client's of the same id waits on")
            backlog.hold(cid(7), datagram, 1200, from(1), ArrivedOn.Unreported, SocketTicket.FIRST)
            assertEquals(1, backlog.heldOf(cid(7), from(1)), "one held after it is judged for itself")
            val turns = List(4) { backlog.oldestStanding().also { backlog.dropOldest() } }
            assertEquals(listOf(Standing.Waiting, Standing.Withdrawn, Standing.Waiting, Standing.Waiting), turns)
            assertEquals(0, backlog.heldOf(cid(7), from(1)), "the second wave starts from nothing")
        }
    }

    @Test
    fun anIdThatSharesAnotherIdsCounterIsNotTakenForIt() {
        val backlog = InitialBacklog(capacity = 8, CountingChunks())
        // Sixteen counters for a capacity of eight: a few hundred ids land on every one of them.
        for (n in 0 until 8) backlog.holdNumbered(n)
        for (n in 8L until 400L) assertEquals(0, backlog.heldOf(cid(n), from(0)), "id $n is not held")
        for (n in 0 until 8) assertEquals(1, backlog.heldOf(cid(n.toLong()), from(n)))
    }
}
