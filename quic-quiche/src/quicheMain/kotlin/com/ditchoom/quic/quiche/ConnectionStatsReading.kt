package com.ditchoom.quic.quiche

import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.network.NetworkId
import com.ditchoom.quic.QuicConnectionStats
import com.ditchoom.quic.QuicDatagramDrops
import com.ditchoom.quic.QuicPath
import com.ditchoom.quic.QuicPathEnds
import com.ditchoom.quic.QuicPathUse
import com.ditchoom.quic.QuicRoundTrip
import com.ditchoom.quic.QuicStatsRead
import kotlin.time.Duration

/**
 * Per-path statistics snapshot — the typed view of quiche's `quiche_path_stats` struct
 * (`quiche_conn_path_stats`), the
 * observation channel that lets a recorded trace assert the connection *responded* to loss/RTT
 * the same way on replay.
 *
 * Field subset (documented omissions from the C struct):
 *  - `dgram_recv`/`dgram_sent` — connection-level datagram counters are on [QuicConnStats].
 *  - `max_bandwidth`/`startup_exit_cwnd` — CC-tuning diagnostics, not needed by the trace tier.
 */
internal data class QuicPathStats(
    /** The path's address on this side, as quiche has it. */
    val local: PeerKey,
    /** The peer's address on it. */
    val remote: PeerKey,
    /** Raw `validation_state` (ssize_t) — quiche's path validation progress. */
    val validationState: Long,
    /** Whether this path is active. */
    val active: Boolean,
    /** QUIC packets received on this path. */
    val recv: Long,
    /** QUIC packets sent on this path. */
    val sent: Long,
    /** QUIC packets lost on this path. */
    val lost: Long,
    /** Sent QUIC packets with retransmitted data on this path. */
    val retrans: Long,
    /** Times the PTO (probe timeout) fired — the normalized loss-event metric. */
    val totalPtoCount: Long,
    /** Estimated round-trip time of the path. */
    val rtt: Duration,
    /** Minimum observed round-trip time. */
    val minRtt: Duration,
    /** Maximum observed round-trip time; zero before the first sample. */
    val maxRtt: Duration,
    /** Estimated round-trip time variation. */
    val rttvar: Duration,
    /** Congestion window, bytes. */
    val cwnd: Long,
    /** Bytes sent on this path. */
    val sentBytes: Long,
    /** Bytes received on this path. */
    val recvBytes: Long,
    /** Bytes lost on this path. */
    val lostBytes: Long,
    /** Stream bytes retransmitted on this path. */
    val streamRetransBytes: Long,
    /** Current PMTU for the path. */
    val pmtu: Long,
    /** Most recent delivery-rate estimate, bytes/s. */
    val deliveryRate: Long,
)

/**
 * Connection-level statistics snapshot — the typed view of quiche's `quiche_stats` struct
 * (`quiche_conn_stats`).
 *
 * Field subset (documented omissions from the C struct):
 *  - reset/stopped stream counts, `*_blocked_*` frame counters, `path_challenge_rx_count`,
 *    `bytes_in_flight_duration_msec`, `tx_buffered_inconsistent` — flow-control/CC diagnostics
 *    outside the trace tier's needs; add when a consumer asserts on them.
 *  - peer transport parameters (`peer_max_idle_timeout`, `peer_max_udp_payload_size`, …) live in
 *    a *different* quiche struct/API (`quiche_conn_peer_transport_params`), deliberately not bound
 *    in this slice — the negotiated values the driver acts on are already visible through the
 *    config/driver seams.
 */
internal data class QuicConnStats(
    /** QUIC packets received on this connection. */
    val recv: Long,
    /** QUIC packets sent on this connection. */
    val sent: Long,
    /** QUIC packets lost. */
    val lost: Long,
    /** Packets marked lost but later acked. */
    val spuriousLost: Long,
    /** Sent packets carrying retransmitted data. */
    val retrans: Long,
    /** Bytes sent. */
    val sentBytes: Long,
    /** Bytes received. */
    val recvBytes: Long,
    /** Bytes acked. */
    val ackedBytes: Long,
    /** Bytes lost. */
    val lostBytes: Long,
    /** Stream bytes retransmitted. */
    val streamRetransBytes: Long,
    /** DATAGRAM frames received. */
    val dgramRecv: Long,
    /** DATAGRAM frames sent. */
    val dgramSent: Long,
    /** Known paths for the connection (index bound for [QuicheApi.connPathStats]). */
    val pathsCount: Long,
)

/** What a connection knows of its paths that quiche does not say. */
internal fun interface KnownPaths {
    /** What the connection does with [path], and the network it runs over. */
    fun placeOf(path: QuicPathStats): PathPlace
}

internal class PathPlace(
    val use: QuicPathUse,
    val network: NetworkId,
)

/**
 * The public statistics of a connection whose counters read [conn], over [paths], with [drops] as its datagram drops.
 */
private fun publicStatsOf(
    conn: QuicConnStats,
    paths: List<QuicPath>,
    drops: QuicDatagramDrops,
): QuicConnectionStats =
    QuicConnectionStats(
        packetsSent = conn.sent,
        packetsReceived = conn.recv,
        packetsLost = conn.lost,
        packetsSpuriouslyLost = conn.spuriousLost,
        packetsRetransmitted = conn.retrans,
        bytesSent = conn.sentBytes,
        bytesReceived = conn.recvBytes,
        bytesAcked = conn.ackedBytes,
        bytesLost = conn.lostBytes,
        streamBytesRetransmitted = conn.streamRetransBytes,
        datagramsSent = conn.dgramSent,
        datagramsReceived = conn.dgramRecv,
        paths = paths,
        datagramDrops = drops,
    )

private fun publicPathOf(
    path: QuicPathStats,
    place: PathPlace,
): QuicPath =
    QuicPath(
        ends = QuicPathEnds(path.local.toSocketAddress(), path.remote.toSocketAddress(), place.network),
        use = place.use,
        // quiche's largest sample is zero until there is one.
        roundTrip =
            if (path.maxRtt == Duration.ZERO) {
                QuicRoundTrip.Assumed(path.rtt)
            } else {
                QuicRoundTrip.Measured(path.rtt, path.minRtt, path.maxRtt, path.rttvar)
            },
        congestionWindowBytes = path.cwnd.bytes,
        pathMtuBytes = path.pmtu.bytes,
        deliveryRateBytesPerSecond = path.deliveryRate,
        probeTimeouts = path.totalPtoCount,
        packetsSent = path.sent,
        packetsReceived = path.recv,
        packetsLost = path.lost,
    )

/** [conn]'s paths as the public type, the one that carries first. One whose validation failed is none. */
private fun QuicheApi.readPaths(
    conn: QuicheConn,
    known: KnownPaths,
): List<QuicPath> {
    val paths = ArrayList<QuicPath>(2)
    var index = 0L
    while (true) {
        val path = connPathStats(conn, index++) ?: return paths
        if (path.validationState < 0 && !path.active) continue
        val shown = publicPathOf(path, known.placeOf(path))
        if (path.active) paths.add(0, shown) else paths.add(shown)
    }
}

/** A connection whose datagram drops nothing counted. */
internal val NO_DATAGRAM_DROPS = QuicDatagramDrops(0, 0, 0, 0, 0, 0, 0)

/** The counters of a binding without the stats call. */
private val UNBOUND_STATS = QuicConnStats(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)

/** [conn]'s counters. A binding without the stats call, a test double, reads as all zero. */
internal fun QuicheApi.readCounters(conn: QuicheConn): QuicConnStats = connStats(conn) ?: UNBOUND_STATS

/** Reads [conn]'s statistics as the public type, its paths as [known] places them, with [drops] as its datagram drops. */
internal fun QuicheApi.readStats(
    conn: QuicheConn,
    known: KnownPaths,
    drops: QuicDatagramDrops = NO_DATAGRAM_DROPS,
): QuicStatsRead = QuicStatsRead.Read(publicStatsOf(readCounters(conn), readPaths(conn, known), drops))
