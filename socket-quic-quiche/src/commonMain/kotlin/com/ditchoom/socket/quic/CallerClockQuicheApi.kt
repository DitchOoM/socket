package com.ditchoom.socket.quic

import kotlin.time.Duration

/**
 * A [QuicheApi] decorator that pins libquiche's per-thread virtual clock (RFC §6.1 caller-clock patch)
 * **immediately before** every connection operation that can advance quiche's recovery/timing state, so
 * the C library's internal `Instant::now()` reads see the driver's virtual time instead of the real wall
 * clock. This is what turns QUIC Tier-A simulation from "trace-prefix-exact ±1 datagram" into bit-exact:
 * loss detection, PTO, RTT sampling, pacing and congestion all become caller-clocked.
 *
 * **Why a decorator and not scattered calls.** Every quiche connection call the driver makes — from the
 * control loop *and* the per-path UDP reader loops — funnels through the one [QuicheApi] instance. Wrapping
 * here sets the clock in the *same synchronous frame* as each FFI call: same OS thread, no suspension and
 * therefore no virtual-time advance can slip between the push ([QuicheVirtualClock.setThreadVirtualTimeNanos]) and
 * quiche's read. Sprinkling `sync()` across the driver's many call sites would instead risk missing one —
 * a silent clock-drift, exactly the bug class the sealed [DriverTime] design exists to prevent.
 *
 * Installed **only** when [clock] reports [DriverTime.Virtual] (see [QuicheDriver]); production keeps the
 * bare backend api and pushes nothing, so libquiche keeps its own wall clock at zero cost. Pass-through for
 * every non-connection call (config, packet parse, cert, stream iterators) via `QuicheApi by delegate`.
 */
internal class CallerClockQuicheApi(
    private val delegate: QuicheApi,
    private val clock: DriverClock,
) : QuicheApi by delegate {
    /**
     * Push the driver's current virtual instant into libquiche for this thread, then run the quiche call.
     * Reads [DriverClock.quicheTime] at this exact synchronous moment so the injected nanos match the
     * virtual clock quiche is about to observe. [DriverTime.Real] is a no-op — nothing is injected.
     */
    private inline fun <T> synced(block: () -> T): T =
        when (val t = clock.quicheTime()) {
            DriverTime.Real -> block()
            is DriverTime.Virtual -> {
                delegate.setThreadVirtualTimeNanos(t.nanos)
                try {
                    block()
                } finally {
                    // The pin must not outlive the call. Driver coroutines migrate across pooled
                    // dispatcher threads, so a pin left behind poisons that OS thread for every
                    // later REAL-clock connection scheduled onto it — those then read a frozen
                    // instant on some calls and the real clock on others, thread by thread.
                    // cleanup()'s clearThreadVirtualTime() can only ever clear the one thread it
                    // happens to run on; scoping here is what actually bounds the pin.
                    delegate.clearThreadVirtualTime()
                }
            }
        }

    override fun connRecv(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
        recvInfo: QuicheRecvInfo,
    ): Int = synced { delegate.connRecv(conn, buf, bufLen, recvInfo) }

    override fun connSend(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
        sendInfo: QuicheSendInfo,
    ): Int = synced { delegate.connSend(conn, buf, bufLen, sendInfo) }

    override fun connStreamRecv(
        conn: QuicheConn,
        streamId: QuicStreamId,
        buf: Long,
        bufLen: Int,
    ): StreamRecvResult = synced { delegate.connStreamRecv(conn, streamId, buf, bufLen) }

    override fun connStreamRecvStep(
        conn: QuicheConn,
        streamId: QuicStreamId,
        buf: Long,
        bufLen: Int,
    ): StreamRecvStep = synced { delegate.connStreamRecvStep(conn, streamId, buf, bufLen) }

    override fun connStreamSend(
        conn: QuicheConn,
        streamId: QuicStreamId,
        buf: Long,
        bufLen: Int,
        fin: Boolean,
    ): StreamSendResult = synced { delegate.connStreamSend(conn, streamId, buf, bufLen, fin) }

    override fun connStreamSendStep(
        conn: QuicheConn,
        streamId: QuicStreamId,
        buf: Long,
        bufLen: Int,
        fin: Boolean,
    ): StreamSendStep = synced { delegate.connStreamSendStep(conn, streamId, buf, bufLen, fin) }

    override fun connStreamShutdown(
        conn: QuicheConn,
        streamId: QuicStreamId,
        direction: Int,
        err: Long,
    ): Int = synced { delegate.connStreamShutdown(conn, streamId, direction, err) }

    override fun connDgramSend(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int = synced { delegate.connDgramSend(conn, buf, bufLen) }

    override fun connDgramRecv(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): StreamRecvResult = synced { delegate.connDgramRecv(conn, buf, bufLen) }

    override fun connIsTimedOut(conn: QuicheConn): Boolean = synced { delegate.connIsTimedOut(conn) }

    override fun connTimeout(conn: QuicheConn): Duration? = synced { delegate.connTimeout(conn) }

    override fun connOnTimeout(conn: QuicheConn) = synced { delegate.connOnTimeout(conn) }

    override fun connSendAckEliciting(conn: QuicheConn): Int = synced { delegate.connSendAckEliciting(conn) }

    override fun connProbeNow(conn: QuicheConn): Int = synced { delegate.connProbeNow(conn) }

    override fun connRequeuePath(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): Int = synced { delegate.connRequeuePath(conn, localAddr, localLen, peerAddr, peerLen) }

    override fun connSetHandshakePtoCeiling(
        conn: QuicheConn,
        ceiling: PtoCeiling,
    ) = synced { delegate.connSetHandshakePtoCeiling(conn, ceiling) }

    override fun connHandshakePtoCeilingHeld(conn: QuicheConn): Boolean = synced { delegate.connHandshakePtoCeilingHeld(conn) }

    override fun connClose(
        conn: QuicheConn,
        error: QuicError,
    ): Int = synced { delegate.connClose(conn, error) }

    override fun connProbePath(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): ProbeOutcome = synced { delegate.connProbePath(conn, localAddr, localLen, peerAddr, peerLen) }

    override fun connProbePathWith(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
        initialRttNanos: Long,
    ): ProbeOutcome = synced { delegate.connProbePathWith(conn, localAddr, localLen, peerAddr, peerLen, initialRttNanos) }

    override fun connMigrate(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): MigrateOutcome = synced { delegate.connMigrate(conn, localAddr, localLen, peerAddr, peerLen) }

    override fun connRetireDcid(
        conn: QuicheConn,
        dcidSeq: Long,
    ): Int = synced { delegate.connRetireDcid(conn, dcidSeq) }

    override fun connMigrateSource(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        seqOut: Long,
    ): Int = synced { delegate.connMigrateSource(conn, localAddr, localLen, seqOut) }

    override fun connStats(conn: QuicheConn): QuicConnStats? = synced { delegate.connStats(conn) }

    override fun connLossEvidence(conn: QuicheConn): Long = synced { delegate.connLossEvidence(conn) }

    override fun connRecvGaps(conn: QuicheConn): Long = synced { delegate.connRecvGaps(conn) }

    override fun connPathStats(
        conn: QuicheConn,
        pathIdx: Long,
    ): QuicPathStats? = synced { delegate.connPathStats(conn, pathIdx) }

    override fun connPeerTransportParams(conn: QuicheConn): PeerTransportParams = synced { delegate.connPeerTransportParams(conn) }

    override fun connActivePathRttNanos(conn: QuicheConn): Long = synced { delegate.connActivePathRttNanos(conn) }

    override fun connActivePathProbes(conn: QuicheConn): Long = synced { delegate.connActivePathProbes(conn) }
}
