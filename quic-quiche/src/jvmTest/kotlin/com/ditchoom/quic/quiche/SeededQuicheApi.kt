package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.sim.QuicheEntropy
import com.ditchoom.quic.quiche.sim.QuicheEntropySource
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration

/**
 * A [QuicheApi] decorator for a simulated connection on the simulation library: it pins quiche's own random draws
 * (packet-number skips, PATH_CHALLENGE data) around every connection call, so a run is a function of its seed. A random packet-number skip changes the peer's ACK ranges, and with
 * them the size of every ACK that follows.
 *
 * Each call pins a state derived from the connection's seed and from how many calls it has made, so the draws a
 * connection sees depend on its own call sequence: not on the thread, nor on what another connection did in
 * between. [role] keeps a client and its server on one seed from drawing the same sequence. The pin is released
 * before the call returns, because a connection's turns move across pooled threads.
 *
 * Given to the connection as its api: the draws are pinned first and released last.
 */
internal class SeededQuicheApi(
    private val delegate: QuicheApi,
    source: QuicheEntropySource,
    role: QuicRole,
) : QuicheApi by delegate {
    private val entropy: QuicheEntropy =
        when (val e = source.quicheEntropy()) {
            QuicheEntropy.Os -> e
            is QuicheEntropy.Seeded ->
                QuicheEntropy.Seeded(
                    mix(
                        e.seed xor
                            when (role) {
                                QuicRole.Client -> CLIENT_STREAM
                                QuicRole.Server -> SERVER_STREAM
                            },
                    ),
                    e.pin,
                )
        }

    private val calls = AtomicLong(0L)

    private inline fun <T> seeded(block: () -> T): T =
        when (val e = entropy) {
            QuicheEntropy.Os -> block()
            is QuicheEntropy.Seeded -> {
                e.pin.setThreadRandomState(mix(e.seed + calls.getAndIncrement() * GOLDEN_GAMMA))
                try {
                    block()
                } finally {
                    e.pin.clearThreadRandomState()
                }
            }
        }

    override fun connRecv(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
        recvInfo: QuicheRecvInfo,
    ): Int = seeded { delegate.connRecv(conn, buf, bufLen, recvInfo) }

    override fun connSend(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
        sendInfo: QuicheSendInfo,
    ): Int = seeded { delegate.connSend(conn, buf, bufLen, sendInfo) }

    override fun connStreamRecv(
        conn: QuicheConn,
        streamId: QuicStreamId,
        buf: Long,
        bufLen: Int,
    ): StreamRecvResult = seeded { delegate.connStreamRecv(conn, streamId, buf, bufLen) }

    override fun connStreamRecvStep(
        conn: QuicheConn,
        streamId: QuicStreamId,
        buf: Long,
        bufLen: Int,
    ): StreamRecvStep = seeded { delegate.connStreamRecvStep(conn, streamId, buf, bufLen) }

    override fun connStreamSend(
        conn: QuicheConn,
        streamId: QuicStreamId,
        buf: Long,
        bufLen: Int,
        fin: Boolean,
    ): StreamSendResult = seeded { delegate.connStreamSend(conn, streamId, buf, bufLen, fin) }

    override fun connStreamSendStep(
        conn: QuicheConn,
        streamId: QuicStreamId,
        buf: Long,
        bufLen: Int,
        fin: Boolean,
    ): StreamSendStep = seeded { delegate.connStreamSendStep(conn, streamId, buf, bufLen, fin) }

    override fun connStreamShutdown(
        conn: QuicheConn,
        streamId: QuicStreamId,
        direction: Int,
        err: Long,
    ): Int = seeded { delegate.connStreamShutdown(conn, streamId, direction, err) }

    override fun connStreamPriority(
        conn: QuicheConn,
        streamId: QuicStreamId,
        urgency: Int,
        incremental: Boolean,
    ): Int = seeded { delegate.connStreamPriority(conn, streamId, urgency, incremental) }

    override fun connDgramSend(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int = seeded { delegate.connDgramSend(conn, buf, bufLen) }

    override fun connDgramRecv(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): StreamRecvResult = seeded { delegate.connDgramRecv(conn, buf, bufLen) }

    override fun connIsTimedOut(conn: QuicheConn): Boolean = seeded { delegate.connIsTimedOut(conn) }

    override fun connTimeout(conn: QuicheConn): Duration? = seeded { delegate.connTimeout(conn) }

    override fun connOnTimeout(conn: QuicheConn) = seeded { delegate.connOnTimeout(conn) }

    override fun connSendAckEliciting(conn: QuicheConn): Int = seeded { delegate.connSendAckEliciting(conn) }

    override fun connProbeNow(conn: QuicheConn): Int = seeded { delegate.connProbeNow(conn) }

    override fun connRequeuePath(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): Int = seeded { delegate.connRequeuePath(conn, localAddr, localLen, peerAddr, peerLen) }

    override fun connPathState(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): Int = seeded { delegate.connPathState(conn, localAddr, localLen, peerAddr, peerLen) }

    override fun connRetirePathDcid(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): Int = seeded { delegate.connRetirePathDcid(conn, localAddr, localLen, peerAddr, peerLen) }

    override fun connSetHandshakePtoCeiling(
        conn: QuicheConn,
        ceiling: PtoCeiling,
    ) = seeded { delegate.connSetHandshakePtoCeiling(conn, ceiling) }

    override fun connHandshakePtoCeilingHeld(conn: QuicheConn): Boolean = seeded { delegate.connHandshakePtoCeilingHeld(conn) }

    override fun connClose(
        conn: QuicheConn,
        error: QuicError,
    ): Int = seeded { delegate.connClose(conn, error) }

    override fun connProbePath(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): ProbeOutcome = seeded { delegate.connProbePath(conn, localAddr, localLen, peerAddr, peerLen) }

    override fun connMaxPathId(conn: QuicheConn): PathIdLimit = seeded { delegate.connMaxPathId(conn) }

    override fun connRaiseMaxPathId(
        conn: QuicheConn,
        largest: MultipathId,
    ): Int = seeded { delegate.connRaiseMaxPathId(conn, largest) }

    override fun connScidsLeftOnPath(
        conn: QuicheConn,
        path: MultipathId,
    ): Long = seeded { delegate.connScidsLeftOnPath(conn, path) }

    override fun connNewScidOnPath(
        conn: QuicheConn,
        path: MultipathId,
        scidAddr: Long,
        scidLen: Int,
        resetTokenAddr: Long,
    ): QuicheNumber = seeded { delegate.connNewScidOnPath(conn, path, scidAddr, scidLen, resetTokenAddr) }

    override fun connOpenPath(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
        initialRttNanos: Long,
    ): PathOpening = seeded { delegate.connOpenPath(conn, localAddr, localLen, peerAddr, peerLen, initialRttNanos) }

    override fun connCarryOnPath(
        conn: QuicheConn,
        order: CarryOrder,
    ): Int = seeded { delegate.connCarryOnPath(conn, order) }

    override fun connMovePath(
        conn: QuicheConn,
        path: MultipathId,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): QuicheNumber = seeded { delegate.connMovePath(conn, path, localAddr, localLen, peerAddr, peerLen) }

    override fun connAbandonPath(
        conn: QuicheConn,
        path: MultipathId,
        errorCode: Long,
    ): Int = seeded { delegate.connAbandonPath(conn, path, errorCode) }

    override fun connSetPathWish(
        conn: QuicheConn,
        path: MultipathId,
        wish: PathWish,
    ): Int = seeded { delegate.connSetPathWish(conn, path, wish) }

    override fun connSetStreamPlace(
        conn: QuicheConn,
        streamId: QuicStreamId,
        place: StreamPlace,
    ): Int = seeded { delegate.connSetStreamPlace(conn, streamId, place) }

    override fun connHoldPath(
        conn: QuicheConn,
        path: MultipathId,
        writes: PathWrites,
    ): Int = seeded { delegate.connHoldPath(conn, path, writes) }

    override fun connAnswerWhereAsked(conn: QuicheConn): Int = seeded { delegate.connAnswerWhereAsked(conn) }

    override fun connPaths(
        conn: QuicheConn,
        out: Long,
        maxPaths: Int,
    ): Int = seeded { delegate.connPaths(conn, out, maxPaths) }

    override fun connProbePathWith(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
        initialRttNanos: Long,
    ): ProbeOutcome = seeded { delegate.connProbePathWith(conn, localAddr, localLen, peerAddr, peerLen, initialRttNanos) }

    override fun connMigrate(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): MigrateOutcome = seeded { delegate.connMigrate(conn, localAddr, localLen, peerAddr, peerLen) }

    override fun connRetireDcid(
        conn: QuicheConn,
        dcidSeq: Long,
    ): Int = seeded { delegate.connRetireDcid(conn, dcidSeq) }

    override fun connMigrateSource(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        seqOut: Long,
    ): Int = seeded { delegate.connMigrateSource(conn, localAddr, localLen, seqOut) }

    override fun connStats(conn: QuicheConn): QuicConnStats? = seeded { delegate.connStats(conn) }

    override fun connLossEvidence(conn: QuicheConn): Long = seeded { delegate.connLossEvidence(conn) }

    override fun connAckedBytes(conn: QuicheConn): Long = seeded { delegate.connAckedBytes(conn) }

    override fun connRecvGaps(conn: QuicheConn): Long = seeded { delegate.connRecvGaps(conn) }

    override fun connSkippedNumbers(conn: QuicheConn): Long = seeded { delegate.connSkippedNumbers(conn) }

    override fun connRecvRoom(conn: QuicheConn): Long = seeded { delegate.connRecvRoom(conn) }

    override fun connPathStats(
        conn: QuicheConn,
        pathIdx: Long,
    ): QuicPathStats? = seeded { delegate.connPathStats(conn, pathIdx) }

    override fun connPeerTransportParams(conn: QuicheConn): PeerTransportParams = seeded { delegate.connPeerTransportParams(conn) }

    override fun connActivePathRttNanos(conn: QuicheConn): Long = seeded { delegate.connActivePathRttNanos(conn) }

    override fun connActivePathProbes(conn: QuicheConn): Long = seeded { delegate.connActivePathProbes(conn) }
}

private const val CLIENT_STREAM = 0x434C49454E54L // "CLIENT"

private const val SERVER_STREAM = 0x534552564552L // "SERVER"

private const val GOLDEN_GAMMA = -0x61c8864680b583ebL // 0x9E3779B97F4A7C15

/** splitmix64's finalizer: spreads adjacent inputs (call counts, roles) across the whole state space. */
private fun mix(x: Long): Long {
    var z = x
    z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L // 0xBF58476D1CE4E5B9
    z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L // 0x94D049BB133111EB
    return z xor (z ushr 31)
}
