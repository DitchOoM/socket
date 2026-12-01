package com.ditchoom.socket.quic.core.demux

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

    private companion object {
        const val BACKLOG = 4
        const val SPRAY = 40
        const val PER_INITIAL = EarlyHold.PER_INITIAL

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
