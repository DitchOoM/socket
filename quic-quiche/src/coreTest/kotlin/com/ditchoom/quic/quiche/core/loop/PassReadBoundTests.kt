package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.testing.ConnRig
import com.ditchoom.quic.quiche.core.testing.FakeIo
import com.ditchoom.quic.quiche.core.udp.ArrivedOn
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.ReceiveBatchResult
import com.ditchoom.quic.quiche.core.udp.ReceiveBuffer
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * One pass reads a flooded socket up to its bound and never past it. A batch receive is lent its connection's queue
 * only when a pass serves the connection, after the pass's reads, and the receive asks again from its own thread: one
 * that asks too late for a pass's serve is lent at the next, after a second pass's reads. Two passes' reads fit in the
 * default [DatagramOptions.recvQueueLen] (they are 2 x [MAX_PER_PASS], a quarter of it), so a receiver one pass late loses nothing.
 */
class PassReadBoundTests {
    /** A socket that always holds more: every receive takes [PER_READ] datagrams, short of a full batch. */
    private class Flooded : DatagramBatchIo by FakeIo() {
        override fun receive(into: ReceiveBatch): ReceiveBatchResult {
            repeat(PER_READ) { into.received(into.take() as ReceiveBuffer, LENGTH, PEER, ArrivedOn.Unreported) }
            return ReceiveBatchResult.Got
        }
    }

    @Test
    fun twoPassesOfAFloodedSocketReadNoMoreDatagramsThanAReceiveQueueHolds() {
        val rig = ConnRig(io = Flooded())
        rig.pass()
        val first = rig.loop.counts.datagramsIn
        rig.pass()
        val read = rig.loop.counts.datagramsIn
        val depth = DatagramOptions.Default.recvQueueLen
        assertTrue(read <= depth, "two passes read $read datagrams of a flood ($first in the first); a receive queue holds $depth")
        val bound = 2 * MAX_PER_PASS
        assertTrue(read > bound - 2 * BATCH, "two passes read $read datagrams of a flood, short of $bound by more than a batch each")
    }

    private companion object {
        /** Reads of 60 never land on a bound that is a power of two: the read that would cross it is not begun. */
        const val PER_READ = 60
        const val BATCH = 64
        const val LENGTH = 1_000
        val PEER = PathKey(4, 443, 0L, 0x7F000001L)
    }
}
