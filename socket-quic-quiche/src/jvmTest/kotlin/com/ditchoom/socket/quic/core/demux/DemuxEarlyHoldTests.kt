package com.ditchoom.socket.quic.core.demux

import com.ditchoom.socket.quic.StubQuicheApi
import com.ditchoom.socket.quic.core.demux.ServerRig.Companion.initial
import com.ditchoom.socket.quic.core.demux.ServerRig.Companion.peer
import java.nio.ByteBuffer
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Long-header datagrams that name no connection while Initials wait for admission: the 0-RTT a client sent with its
 * Initial reaches the connection that Initial starts, a few per Initial, and datagrams naming an id no held Initial
 * named take nothing an Initial needs.
 */
class DemuxEarlyHoldTests {
    @Test
    fun aSprayOfLongHeadersNamingNoHeldInitialTakesNoInitialsRoom() {
        val rig = ServerRig(backlog = BACKLOG)
        val random = Random(9)
        rig.io.arrive(initial(random.nextBytes(8)), peer(1))
        repeat(SPRAY) { rig.io.arrive(zeroRtt(random.nextBytes(8), size = 30), peer(100 + it)) }
        repeat(BACKLOG - 1) { rig.io.arrive(initial(random.nextBytes(8)), peer(2 + it)) }
        rig.pass(0)
        assertEquals(
            BACKLOG.toLong(),
            rig.counts.accepted,
            "every real Initial was admitted: ${rig.counts.droppedBacklog} dropped as backlog-full",
        )
        assertEquals(0L, rig.counts.droppedBacklog)
    }

    @Test
    fun theZeroRttOfAHeldInitialReachesItsConnectionAFewPerInitial() {
        val rig = ServerRig()
        val dcid = Random(10).nextBytes(8)
        rig.io.arrive(initial(dcid), peer(1))
        repeat(PER_INITIAL + 2) { rig.io.arrive(zeroRtt(dcid), peer(1)) }
        rig.pass(0)
        assertEquals(1L, rig.counts.accepted)
        assertEquals(PER_INITIAL.toLong(), rig.counts.routed, "the held 0-RTT reached the connection its Initial started")
        assertEquals(2L, rig.counts.droppedUnknown, "past its few, an Initial's 0-RTT is dropped")
    }

    /**
     * Four Initials whose senders fill the hold with junk named for them leave a fifth Initial's 0-RTT room: an
     * unauthenticated sender with a few Initials must not hold every slot until the backlog empties.
     */
    @Test
    fun fourInitialsAndTheirJunkLeaveAFifthInitialRoomForItsZeroRtt() {
        val sizes = ArrayList<Int>()
        val rig = ServerRig(StubQuicheApi().apply { onConnRecv = { sizes += it } })
        val random = Random(11)
        repeat(4) { n ->
            val dcid = random.nextBytes(8)
            rig.io.arrive(initial(dcid), peer(n))
            repeat(PER_INITIAL) { rig.io.arrive(zeroRtt(dcid, size = JUNK), peer(n)) }
        }
        val honest = random.nextBytes(8)
        rig.io.arrive(initial(honest), peer(9))
        repeat(3) { rig.io.arrive(zeroRtt(honest, size = HONEST), peer(9)) }
        rig.pass(0)
        assertEquals(5L, rig.counts.accepted)
        assertEquals(3, sizes.count { it == HONEST }, "the fifth Initial's 0-RTT reached its connection")
    }

    /** Only 0-RTT waits with a held Initial: a Handshake packet naming it takes none of its room. */
    @Test
    fun onlyZeroRttWaitsWithAHeldInitial() {
        val sizes = ArrayList<Int>()
        val rig = ServerRig(StubQuicheApi().apply { onConnRecv = { sizes += it } })
        val dcid = Random(12).nextBytes(8)
        rig.io.arrive(initial(dcid), peer(1))
        repeat(4) { rig.io.arrive(handshake(dcid, size = JUNK), peer(1)) }
        repeat(PER_INITIAL) { rig.io.arrive(zeroRtt(dcid, size = HONEST), peer(1)) }
        rig.pass(0)
        assertEquals(PER_INITIAL, sizes.count { it == HONEST }, "every 0-RTT of the Initial reached its connection")
        assertEquals(0, sizes.count { it == JUNK }, "a Handshake packet was held as if it were 0-RTT")
    }

    /**
     * An Initial held twice (a retransmit, or a client's two-datagram Initial) is waited for once: its copy takes no row,
     * so an older Initial is still waited for and its 0-RTT held.
     */
    @Test
    fun anInitialHeldTwiceIsWaitedForOnce() {
        val sizes = ArrayList<Int>()
        val rig = ServerRig(StubQuicheApi().apply { onConnRecv = { sizes += it } })
        val random = Random(13)
        val oldest = random.nextBytes(8)
        rig.io.arrive(initial(oldest), peer(0))
        val twice = random.nextBytes(8)
        repeat(2) { rig.io.arrive(initial(twice), peer(1)) }
        repeat(EarlyHold.EXPECTED - 2) { rig.io.arrive(initial(random.nextBytes(8)), peer(2 + it)) }
        rig.io.arrive(zeroRtt(oldest, size = HONEST), peer(0))
        rig.pass(0)
        assertEquals(EarlyHold.EXPECTED.toLong(), rig.counts.accepted)
        assertEquals(1, sizes.count { it == HONEST }, "the oldest Initial's 0-RTT reached its connection")
    }

    /** An Initial refused at admission lets go of its held 0-RTT at once, not when the backlog next empties. */
    @Test
    fun aRefusedInitialLetsGoOfItsZeroRttAtOnce() {
        val rig = ServerRig(bounds = AdmissionBounds(perPass = 1, inProgress = 1_000), unencodable = setOf(peer(0)))
        val random = Random(14)
        val refused = random.nextBytes(8)
        rig.io.arrive(initial(refused), peer(0))
        repeat(PER_INITIAL) { rig.io.arrive(zeroRtt(refused), peer(0)) }
        val waiting = random.nextBytes(8)
        rig.io.arrive(initial(waiting), peer(1))
        repeat(2) { rig.io.arrive(zeroRtt(waiting), peer(1)) }
        rig.pass(0)
        assertEquals(0L, rig.counts.accepted, "the first Initial was refused")
        assertEquals(1, rig.admission.backlog.size, "the second Initial still waits")
        assertEquals(2, rig.admission.early.size, "only the waiting Initial's 0-RTT is held")
    }

    private companion object {
        const val BACKLOG = 4
        const val SPRAY = 40
        const val PER_INITIAL = EarlyHold.PER_INITIAL
        const val JUNK = 250
        const val HONEST = 280

        /** A Handshake long header of [size] bytes whose destination id is [dcid]. */
        fun handshake(
            dcid: ByteArray,
            size: Int,
        ): ByteArray = zeroRtt(dcid, size).also { it[0] = 0xE0.toByte() }

        /** A 0-RTT long header of [size] bytes whose destination id is [dcid]. */
        fun zeroRtt(
            dcid: ByteArray,
            size: Int = 300,
        ): ByteArray {
            val out = ByteBuffer.allocate(size)
            out.put(0xD0.toByte()).putInt(1)
            out.put(dcid.size.toByte()).put(dcid)
            out.put(8.toByte()).put(ByteArray(8) { 7 })
            val payload = size - out.position() - 2
            out.put((0x40 or (payload shr 8)).toByte()).put(payload.toByte())
            return out.array()
        }
    }
}
