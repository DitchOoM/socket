@file:Suppress("ktlint:standard:filename") // rule Q names the deciding file path/Paths*: a client's path calls are made here.

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.quic.quiche.EncodedSockAddr
import com.ditchoom.quic.quiche.MigrateOutcome
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.ProbeOutcome
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.SockAddr
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.decodePathKey
import com.ditchoom.quic.quiche.encodeToNative

/** A client's quiche path calls toward its one peer, each named by the local endpoint it leaves from. */
internal class TowardPeer(
    private val q: QuicheConnRef,
    private val first: SinglePath,
) {
    /**
     * Asks quiche to validate the path from [local]: a new path, or another PATH_CHALLENGE on one it holds. The path
     * assumes [prior] until it has an RTT sample, and its challenge leaves past the congestion window.
     */
    fun probe(
        local: SockAddr,
        prior: RttPrior,
    ): ProbeOutcome = q.api.connProbePathWith(q.handle, local.address, local.length, first.peer.address, first.peer.length, prior.nanos)

    fun probe(local: LocalAddr): ProbeOutcome = probe(sockAddrOf(local), local.prior)

    fun migrate(to: LocalAddr): MigrateOutcome {
        val local = sockAddrOf(to)
        return q.api.connMigrate(q.handle, local.address, local.length, first.peer.address, first.peer.length)
    }

    /** What the path from [left] had in flight is resent on the active path. */
    fun requeue(left: LocalAddr) {
        val local = sockAddrOf(left)
        q.api.connRequeuePath(q.handle, local.address, local.length, first.peer.address, first.peer.length)
    }

    /**
     * The destination id the path from [left] holds now is retired (RFC 9000 §5.1.2), named by the path: a peer's Retire
     * Prior To may have moved the path onto another id since it was made. A path that holds none is left as it is.
     */
    fun retire(left: LocalAddr) {
        val local = sockAddrOf(left)
        q.api.connRetirePathDcid(q.handle, local.address, local.length, first.peer.address, first.peer.length)
    }

    /** The endpoint of the loop's socket [ticket], at [local], toward the peer over a network assumed [prior]. */
    fun endpointAt(
        local: PathKey,
        prior: RttPrior,
        ticket: SocketTicket,
        factory: BufferFactory,
    ): LocalAddr {
        val sockAddr = local.encodeToNative(factory)
        return LocalAddr(q.api.decodePathKey(sockAddr.address), recvInfoAt(sockAddr), Made.Here(sockAddr), prior, ticket, first.target)
    }

    private fun recvInfoAt(local: EncodedSockAddr): QuicheRecvInfo =
        q.api.recvInfoNew(first.peer.address, first.peer.length, local.address, local.length)

    private fun sockAddrOf(local: LocalAddr): SockAddr =
        when (val made = local.made) {
            is Made.Here -> SockAddr(made.sockAddr.address, made.sockAddr.length)
            is Made.ByEdge -> first.local
        }
}
