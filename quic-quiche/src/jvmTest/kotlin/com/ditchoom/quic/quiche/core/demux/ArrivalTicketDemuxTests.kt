package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.demux.ServerRig.Companion.initial
import com.ditchoom.quic.quiche.core.demux.ServerRig.Companion.peer
import com.ditchoom.quic.quiche.core.demux.ServerRig.Companion.short
import com.ditchoom.quic.quiche.core.pool.FixedPool
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.udp.ArrivedOn
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.ReceiveBuffer
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.transport.loop.Nanos
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A reply with no connection leaves by the socket its datagram arrived on: the demux routes by id whatever the socket,
 * and the ticket of the arrival socket rides the reply, so it has that socket's 4-tuple.
 */
class ArrivalTicketDemuxTests {
    private val rig = ServerRig()
    private val on = SocketTicket.of(index = 3, generation = 2)
    private val out = SendBatch(nativeBytes(8 * 1500), BatchLimits(8, 1500))
    private val batch = ReceiveBatch(FixedPool(4) { ReceiveBuffer(it, nativeBytes(1500)) }, BatchLimits(4, 1500))

    private fun arrive(bytes: ByteArray) {
        val buffer = assertIs<ReceiveBuffer>(batch.take())
        for (i in bytes.indices) buffer.bytes.putByte(i, bytes[i])
        batch.received(buffer, bytes.size, peer(1), ArrivedOn.Unreported)
    }

    @Test
    fun aStatelessResetLeavesByTheSocketItsDatagramArrivedOn() {
        arrive(short(1L, 2L, size = 40))
        rig.demux.route(batch, out, Nanos(0), on)
        assertEquals(1, out.pending)
        assertEquals(on, out.socketOf(0))
        assertEquals(1L, rig.counts.resetsSent)
    }

    @Test
    fun aVersionNegotiationLeavesByTheSocketItsInitialArrivedOn() {
        val negotiating = ServerRig(NegotiatingApi())
        arrive(initial(Random(1).nextBytes(8), version = 0x0A0A_0A0A))
        negotiating.demux.route(batch, out, Nanos(0), on)
        assertEquals(1, out.pending)
        assertEquals(on, out.socketOf(0))
    }
}

/** quiche that writes a 40-byte Version Negotiation for any unsupported version. */
private class NegotiatingApi(
    real: StubQuicheApi = StubQuicheApi(),
) : QuicheApi by real {
    override fun negotiateVersion(
        scidAddr: Long,
        scidLen: Int,
        dcidAddr: Long,
        dcidLen: Int,
        outAddr: Long,
        outLen: Int,
    ) = 40
}
