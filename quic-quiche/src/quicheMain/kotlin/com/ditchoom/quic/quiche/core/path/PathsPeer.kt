@file:Suppress("ktlint:standard:filename") // rule Q names the deciding file path/Paths*: a client's path calls are made here.

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.quiche.MigrateOutcome
import com.ditchoom.quic.quiche.PathOpening
import com.ditchoom.quic.quiche.ProbeOutcome
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.SockAddr
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.decodePeerKey
import com.ditchoom.quic.quiche.encodeToNative
import com.ditchoom.udp.EncodedSockAddr

/** A client's quiche path calls toward its one peer, each named by the local endpoint it leaves from. */
internal class TowardPeer(
    private val q: QuicheConnRef,
    private val opened: SinglePath,
    private val factory: BufferFactory,
) {
    /**
     * Asks quiche to validate the path from [local]: a new path, or another PATH_CHALLENGE on one it holds. The path
     * assumes [prior] until it has an RTT sample, and its challenge leaves past the congestion window.
     */
    fun probe(at: LocalAddr): PathAnswer {
        val local = sockAddrOf(at)
        val probed =
            q.api.connProbePathWith(
                q.handle,
                local.address,
                local.length,
                opened.peer.address,
                opened.peer.length,
                at.end.prior.nanos,
            )
        return when (probed) {
            is ProbeOutcome.Probed -> PathAnswer.Done
            is ProbeOutcome.Rejected -> PathAnswer.Refused(probed.code)
        }
    }

    /** The memory quiche writes its paths' standing into. */
    fun table(): TableMade = PathTable.of(q, factory)

    /** Opens a path of its own id from [at] (RFC 10069 section 3.1): asked as [probe] asks, and answered with the id. */
    fun open(at: LocalAddr): PathOpening {
        val local = sockAddrOf(at)
        return q.api.connOpenPath(q.handle, local.address, local.length, opened.peer.address, opened.peer.length, at.end.prior.nanos)
    }

    fun migrate(to: LocalAddr): PathAnswer {
        val local = sockAddrOf(to)
        return when (val moved = q.api.connMigrate(q.handle, local.address, local.length, opened.peer.address, opened.peer.length)) {
            is MigrateOutcome.Migrated -> PathAnswer.Done
            is MigrateOutcome.Rejected -> PathAnswer.Refused(moved.code)
        }
    }

    /** What the path from [left] had in flight is resent on the active path. */
    fun requeue(left: LocalAddr) {
        val local = sockAddrOf(left)
        q.api.connRequeuePath(q.handle, local.address, local.length, opened.peer.address, opened.peer.length)
    }

    /**
     * The destination id the path from [left] holds now is retired (RFC 9000 §5.1.2), named by the path: a peer's Retire
     * Prior To may have moved the path onto another id since it was made. A path that holds none is left as it is.
     */
    fun retire(left: LocalAddr) {
        val local = sockAddrOf(left)
        q.api.connRetirePathDcid(q.handle, local.address, local.length, opened.peer.address, opened.peer.length)
    }

    /** The end the connect opened on, the loop's first socket. */
    fun first(): LocalAddr =
        LocalAddr(
            PathEnd(q.api.decodePeerKey(opened.local.address), SocketTicket.FIRST, RttPrior.CONFIGURED),
            opened.recvInfo,
            Made.ByEdge,
            opened.target,
        )

    /** The end of the loop's socket [ticket], at [local], toward the peer over a network assumed [prior]. */
    fun endAt(
        local: PeerKey,
        prior: RttPrior,
        ticket: SocketTicket,
    ): LocalAddr {
        val sockAddr = local.encodeToNative(factory)
        val end = PathEnd(q.api.decodePeerKey(sockAddr.address), ticket, prior)
        return LocalAddr(end, recvInfoAt(sockAddr), Made.Here(sockAddr), opened.target)
    }

    private fun recvInfoAt(local: EncodedSockAddr): QuicheRecvInfo =
        q.api.recvInfoNew(opened.peer.address, opened.peer.length, local.address, local.length)

    private fun sockAddrOf(local: LocalAddr): SockAddr =
        when (val made = local.made) {
            is Made.Here -> SockAddr(made.sockAddr.address, made.sockAddr.length)
            is Made.ByEdge -> opened.local
        }
}
