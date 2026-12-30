@file:Suppress("ktlint:standard:filename") // rule Q names the deciding file path/Paths*: every Paths variant lives in one.

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.quiche.KnownPaths
import com.ditchoom.quic.quiche.QuicConnStats
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.QuicheSendInfo
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.life.RttSample
import com.ditchoom.quic.quiche.core.udp.SockAddr
import com.ditchoom.quic.quiche.readCounters
import com.ditchoom.quic.quiche.readStats
import kotlin.time.Duration

/**
 * The path a connection was opened on: what quiche is told about each datagram that arrives on it, and where each
 * one it writes goes. Both sockaddrs must outlive the infos, which keep pointers to them.
 */
internal class SinglePath(
    private val q: QuicheConnRef,
    val peer: SockAddr,
    val local: SockAddr,
    val target: SendTarget,
) {
    val recvInfo: QuicheRecvInfo = q.api.recvInfoNew(peer.address, peer.length, local.address, local.length)
    val sendInfo: QuicheSendInfo = q.api.sendInfoNew()

    /** What quiche's statistics for the path say now. Allocates: read only on a handshake's rare events. */
    fun read(): PathRead {
        val stats = q.api.connPathStats(q.handle, 0L) ?: return PathRead.Unread
        val sample = if (stats.minRtt == Duration.ZERO) RttSample.None else RttSample.Sampled(stats.rtt)
        return PathRead.Read(stats.recv, stats.totalPtoCount, sample, stats.lost)
    }

    /** The connection's statistics and those of its paths, as [known] places them. Allocates: read on request only. */
    fun stats(known: KnownPaths): QuicStatsRead = q.api.readStats(q.handle, known)

    /** The connection's counters alone. */
    fun counters(): QuicConnStats = q.api.readCounters(q.handle)
}

/** A reading of the path's statistics. */
internal sealed interface PathRead {
    /** quiche gave no statistics. */
    data object Unread : PathRead

    class Read(
        /** Packets received on the path. */
        val received: Long,
        /** PTO expiries on the path. */
        val probes: Long,
        val rtt: RttSample,
        /** Packets quiche declared lost on the path. */
        val lost: Long = 0L,
    ) : PathRead
}
