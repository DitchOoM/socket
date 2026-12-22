package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.demux.ServerRig.Companion.initial
import com.ditchoom.quic.quiche.core.demux.ServerRig.Companion.peer
import com.ditchoom.quic.quiche.core.demux.ServerRig.Companion.short
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What a connection's `recv_info` costs, on a virtual clock and a fake socket: one per accepted connection, none per datagram.
 * The count is the claim, so it holds at any number of peers; the same claim over real handshakes is
 * `CoreServerAdmissionTests`, kept small because a real handshake costs a bound socket each.
 */
class ServerRecvInfoTests {
    private class CountingApi(
        private val real: StubQuicheApi = StubQuicheApi(),
    ) : QuicheApi by real {
        var recvInfos = 0
            private set

        override fun recvInfoNew(
            fromAddr: Long,
            fromAddrLen: Int,
            toAddr: Long,
            toAddrLen: Int,
        ): QuicheRecvInfo {
            recvInfos++
            return real.recvInfoNew(fromAddr, fromAddrLen, toAddr, toAddrLen)
        }
    }

    @Test
    fun establishedPeersThatSendAgainBuildNoRecvInfoAndOnlyAcceptedConnectionsBuildOne() {
        val api = CountingApi()
        val peers = 1_024
        val rig = ServerRig(api, bounds = AdmissionBounds(perPass = peers, inProgress = peers), backlog = peers)
        repeat(peers) { rig.io.arrive(initial(Random(it).nextBytes(8)), peer(it)) }
        var passes = 0L
        while (rig.io.unread > 0) rig.pass(passes++)
        assertEquals(peers.toLong(), rig.counts.accepted, "peers accepted")
        // Each peer sends again and again after it is established.
        repeat(ROUNDS) { round ->
            rig.accepted.forEachIndexed { n, accepted -> rig.io.arrive(short(accepted.scid0, accepted.scid1), peer(n)) }
            while (rig.io.unread > 0) rig.pass(passes++)
        }
        assertEquals((peers * ROUNDS).toLong(), rig.counts.routed, "every later datagram was routed to its connection")
        assertEquals(peers.toLong(), rig.counts.recvInfosBuilt, "recv_infos the server built: one per accepted connection")
        assertEquals(peers, api.recvInfos, "recv_infos quiche was asked for: none for a datagram")
    }

    private companion object {
        const val ROUNDS = 3
    }
}
