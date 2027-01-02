@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.buffer.UnsafeMemory
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseFrameType
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicTransportError
import com.ditchoom.quic.fold
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.path.PathStanding
import com.ditchoom.quic.quiche.core.stream.QUICHE_ERR_STREAM_RESET
import com.ditchoom.quic.quiche.core.stream.QUICHE_ERR_STREAM_STOPPED
import com.ditchoom.quic.quiche.core.time.LoopClock
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration

/**
 * Minimal [QuicheApi] stub for connection unit tests. All native calls are no-ops.
 * Controllable via [established], [closed], and [streamRecvStep].
 *
 * Lives in `src/sharedQuicheTestSuites/kotlin` rather than `commonTest` because the suites that
 * use it do: `androidInstrumentedTest` deliberately does **not** `dependsOn(commonTest)`, and this
 * directory is `srcDir`'d into both, so one copy of the double serves jvm/apple/linux *and* the device
 * lane. It is `internal`, so each compilation gets its own — there is no cross-source-set leak. See
 * DitchOoM/socket#390.
 */
internal class StubQuicheApi(
    /**
     * The time each datagram is stamped with ([sendInfoAtNanos]): quiche's own now, read as it writes, which a real
     * quiche stamps its first datagram with. Zero unless the stub shares a clock with the loop it runs on.
     */
    private val sendStamp: LoopClock = LoopClock { Nanos(0L) },
) : QuicheApi {
    @Volatile var established = true

    @Volatile var closed = false

    /** If non-null, [connPeerError] returns it — simulates the peer's typed CONNECTION_CLOSE reason. */
    @Volatile var peerError: QuicError? = null

    /** The frame the peer's close blamed, which [connPeerClose] reports with [peerError]. */
    @Volatile var peerCloseFrame: QuicCloseFrameType = QuicCloseFrameType.NotNamed

    /** The reason phrase of the peer's close, which [connPeerClose] copies out as UTF-8 with [peerError]. */
    @Volatile var peerCloseReason: String = ""

    /** If non-null, [connLocalError] returns it — simulates our local typed CONNECTION_CLOSE reason. */
    @Volatile var localError: QuicError? = null

    /** What every stream read answers once [streamRecvSteps] and [streamRecvSequence] are drained: nothing yet. */
    @Volatile var streamRecvStep: StreamRecvStep = StreamRecvStep.error(StreamRecvStep.QUICHE_ERR_DONE_CODE)

    /** Drained first by a stream read (as [connStreamRecvStep]); falls back to [streamRecvStep] when empty. */
    val streamRecvSteps: ArrayDeque<StreamRecvStep> = ArrayDeque()

    /**
     * If non-null, the next [connSend] returns this value (then resets to null).
     * Lets tests force a single send iteration without a real congestion-control state machine.
     */
    @Volatile var connSendOnce: Int? = null

    /**
     * When true, the FIRST [connSend] observed *after [connClose] has been called* returns one
     * datagram (1300B), then stops. This deterministically forces a single send during the close's
     * follow-up work, and only then, since every pre-close send happens before [connClose]. Tests gate that
     * send to pin the connection between completing the close and syncing its state, with no dependence on
     * connSendOnce timing or scheduler luck.
     */
    @Volatile var emitOneDatagramOnClose = false

    @Volatile private var closeInitiated = false

    @Volatile private var closeDatagramEmitted = false

    // --- Config (all no-ops) ---
    override fun configNew(version: Int) = QuicheConfig(1L)

    override fun configFree(config: QuicheConfig) {}

    override fun configSetApplicationProtos(
        config: QuicheConfig,
        protosAddr: Long,
        protosLen: Int,
    ) = 0

    override fun configSetMaxIdleTimeout(
        config: QuicheConfig,
        timeout: Long,
    ) {}

    override fun configSetMaxRecvUdpPayloadSize(
        config: QuicheConfig,
        size: Long,
    ) {}

    override fun configSetMaxSendUdpPayloadSize(
        config: QuicheConfig,
        size: Long,
    ) {}

    override fun configSetInitialMaxData(
        config: QuicheConfig,
        v: Long,
    ) {}

    override fun configSetInitialMaxStreamDataBidiLocal(
        config: QuicheConfig,
        v: Long,
    ) {}

    override fun configSetInitialMaxStreamDataBidiRemote(
        config: QuicheConfig,
        v: Long,
    ) {}

    override fun configSetInitialMaxStreamDataUni(
        config: QuicheConfig,
        v: Long,
    ) {}

    override fun configSetInitialMaxStreamsBidi(
        config: QuicheConfig,
        v: Long,
    ) {}

    override fun configSetInitialMaxStreamsUni(
        config: QuicheConfig,
        v: Long,
    ) {}

    override fun configSetDisableActiveMigration(
        config: QuicheConfig,
        v: Boolean,
    ) {}

    override fun configSetActiveConnectionIdLimit(
        config: QuicheConfig,
        v: Long,
    ) {}

    override fun configVerifyPeer(
        config: QuicheConfig,
        v: Boolean,
    ) {}

    override fun configEnablePacing(
        config: QuicheConfig,
        v: Boolean,
    ) {}

    override fun configSetMaxPacingRate(
        config: QuicheConfig,
        v: Long,
    ) {}

    override fun configSetCcAlgorithm(
        config: QuicheConfig,
        algo: Int,
    ) {}

    override fun configEnableHystart(
        config: QuicheConfig,
        v: Boolean,
    ) {}

    override fun configSetInitialCongestionWindowPackets(
        config: QuicheConfig,
        packets: Long,
    ) {}

    override fun configSetMaxConnectionWindow(
        config: QuicheConfig,
        v: Long,
    ) {}

    override fun configSetMaxStreamWindow(
        config: QuicheConfig,
        v: Long,
    ) {}

    override fun configDiscoverPmtu(
        config: QuicheConfig,
        v: Boolean,
    ) {}

    override fun configEnableEarlyData(config: QuicheConfig) {}

    override fun configSetTicketKey(
        config: QuicheConfig,
        keyAddr: Long,
        keyLen: Int,
    ) = 0

    override fun configSetStatelessResetToken(
        config: QuicheConfig,
        tokenAddr: Long,
    ) {
        resetTokens += ByteArray(RESET_TOKEN_BYTES) { UnsafeMemory.getByte(tokenAddr + it) }
    }

    /** Every stateless reset token [configSetStatelessResetToken] set, in order: one per accept on a server. */
    val resetTokens: MutableList<ByteArray> = mutableListOf()

    override fun configGrease(
        config: QuicheConfig,
        v: Boolean,
    ) {}

    // --- Connection ---
    override fun connect(
        serverNameAddr: Long,
        serverNameLen: Int,
        scidAddr: Long,
        scidLen: Int,
        localAddr: Long,
        localAddrLen: Int,
        peerAddr: Long,
        peerAddrLen: Int,
        config: QuicheConfig,
    ) = QuicheConn(1L)

    override fun connFree(conn: QuicheConn) {}

    /**
     * Hook invoked on every [connRecv] with the packet length — lets a test see what the connection fed to quiche
     * and in what order. Null (the default) does nothing.
     */
    @Volatile var onConnRecv: ((Int) -> Unit)? = null

    /** The recv_info each [connRecv] was given, in order: where the driver said each packet arrived. */
    @Volatile var recvArrivals: List<QuicheRecvInfo> = emptyList()

    @Volatile private var recvInfosMade = 0L

    override fun connRecv(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
        recvInfo: QuicheRecvInfo,
    ): Int {
        recvArrivals = recvArrivals + recvInfo
        onConnRecv?.invoke(bufLen)
        return 0
    }

    override fun connSend(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
        sendInfo: QuicheSendInfo,
    ): Int {
        if (emitOneDatagramOnClose && closeInitiated && !closeDatagramEmitted) {
            closeDatagramEmitted = true
            return 1300
        }
        val once = connSendOnce
        if (once != null) {
            connSendOnce = null
            return once
        }
        connSendQueue.removeFirstOrNull()?.let { return it }
        return connSendFallback
    }

    /** The oldest of [connSendQueue] whose address in [sendInfoFromAddrQueue] is [fromAddr]: a send from one path takes no other path's. */
    override fun connSendFrom(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
        fromAddr: Long,
        fromLen: Int,
        sendInfo: QuicheSendInfo,
    ): Int {
        val at = connSendQueue.indices.firstOrNull { sendInfoFromAddrQueue.getOrNull(it) == fromAddr } ?: return 0
        sendInfoFromAddrQueue.removeAt(at)
        sendInfoFromAddrQueue.addFirst(fromAddr)
        return connSendQueue.removeAt(at)
    }

    /**
     * What [connSend] returns once every scripted seam above is exhausted — every call, forever. `0`
     * (nothing to send) by default, so existing tests are unchanged; a quiche error code here models a
     * connection quiche refuses to send on at all (DitchOoM/socket#764/#765's `-6`).
     */
    @Volatile var connSendFallback: Int = 0

    /**
     * Scripted [connSend] queue, drained one value per call in FIFO order — after
     * [emitOneDatagramOnClose] and [connSendOnce] have had their say, so neither existing seam's
     * behavior changes. **Empty by default**, so every existing test keeps falling through to `0`.
     */
    val connSendQueue: ArrayDeque<Int> = ArrayDeque()

    /** As quiche does, a read of no bytes says whether there are any and takes none. */
    private fun nextStreamRecv(room: Int): StreamRecvStep {
        val next = streamRecvSteps.firstOrNull() ?: return streamRecvStep
        val waiting = next.fold(more = { it }, last = { it }, nothingYet = { 0 }, gone = { 0 }, reset = { 0 }, error = { 0 })
        if (room == 0 && waiting > 0) return StreamRecvStep.data(0, fin = false)
        return streamRecvSteps.removeFirst()
    }

    override fun connStreamRecvStep(
        conn: QuicheConn,
        streamId: QuicStreamId,
        buf: Long,
        bufLen: Int,
    ): StreamRecvStep = nextStreamRecv(bufLen)

    override fun connStreamRecv(
        conn: QuicheConn,
        streamId: QuicStreamId,
        buf: Long,
        bufLen: Int,
    ): StreamRecvResult = nextStreamRecv(bufLen).toResult()

    /** When set, [connStreamSend] returns this instead of [bufLen] — e.g. -1 (QUICHE_ERR_DONE) or a real error. */
    @Volatile var connStreamSendResult: Int? = null

    /** Peer application error code [connStreamSend] reports alongside a STREAM_STOPPED/RESET result. */
    @Volatile var connStreamSendErrorCode: QuicAppErrorCode? = null

    override fun connStreamSendStep(
        conn: QuicheConn,
        streamId: QuicStreamId,
        buf: Long,
        bufLen: Int,
        fin: Boolean,
    ): StreamSendStep = StreamSendStep.of(connStreamSendResult ?: bufLen) { connStreamSendErrorCode ?: QuicAppErrorCode(0) }

    // The interface's own send. Real quiche writes out_error_code only
    // on STREAM_STOPPED / STREAM_RESET (0 when the peer used 0), so a normal send carries no code.
    override fun connStreamSend(
        conn: QuicheConn,
        streamId: QuicStreamId,
        buf: Long,
        bufLen: Int,
        fin: Boolean,
    ): StreamSendResult {
        val result = connStreamSendResult ?: bufLen
        val code =
            if (result == QUICHE_ERR_STREAM_STOPPED || result == QUICHE_ERR_STREAM_RESET) {
                connStreamSendErrorCode ?: QuicAppErrorCode(0)
            } else {
                connStreamSendErrorCode
            }
        return StreamSendResult(result, code)
    }

    /** What [connStreamCapacity] reports for every stream: writable by default, like an idle real stream. */
    @Volatile var streamCapacity: Long = 1L shl 20

    override fun connStreamCapacity(
        conn: QuicheConn,
        streamId: QuicStreamId,
    ): Long = streamCapacity

    /** What [connPeerStreamsLeftBidi] reports: effectively unlimited by default, like a generous peer. */
    @Volatile var peerStreamsLeftBidi: Long = Long.MAX_VALUE

    /** What [connPeerStreamsLeftUni] reports. */
    @Volatile var peerStreamsLeftUni: Long = Long.MAX_VALUE

    override fun connPeerStreamsLeftBidi(conn: QuicheConn): Long = peerStreamsLeftBidi

    override fun connPeerStreamsLeftUni(conn: QuicheConn): Long = peerStreamsLeftUni

    /** Records each [connStreamShutdown] call as (streamId, direction, errorCode) so tests can assert resets. */
    val streamShutdowns = mutableListOf<Triple<Long, Int, Long>>()

    override fun connStreamShutdown(
        conn: QuicheConn,
        streamId: QuicStreamId,
        direction: Int,
        err: Long,
    ): Int {
        streamShutdowns += Triple(streamId.id, direction, err)
        return 0
    }

    /** Records each [connStreamPriority] call as (streamId, urgency, incremental). */
    val streamPriorities = mutableListOf<Triple<Long, Int, Boolean>>()

    override fun connStreamPriority(
        conn: QuicheConn,
        streamId: QuicStreamId,
        urgency: Int,
        incremental: Boolean,
    ): Int {
        streamPriorities += Triple(streamId.id, urgency, incremental)
        return 0
    }

    /** Length [connPeerCert] reports (0 = "no peer certificate"). The stub has no real native [buf] to
     *  copy into, so it never writes — driver-plumbing tests only assert on the returned length. */
    @Volatile var peerCertLen: Int = 0

    override fun connPeerCert(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ) = peerCertLen

    /** Lengths [connPeerCertChainAt] reports, leaf first; past the end it reports 0. Never writes, as above. */
    @Volatile var peerCertChainLens: List<Int> = emptyList()

    override fun connPeerCertChainAt(
        conn: QuicheConn,
        index: Int,
        buf: Long,
        bufLen: Int,
    ) = peerCertChainLens.getOrElse(index) { 0 }

    override fun connPeerError(conn: QuicheConn): QuicError? = peerError

    override fun connPeerClose(
        conn: QuicheConn,
        reasonOut: Long,
        reasonCapacity: Int,
    ): QuichePeerClose {
        val error = peerError ?: return QuichePeerClose.NotClosed
        val reason = peerCloseReason.encodeToByteArray()
        for (i in 0 until minOf(reason.size, reasonCapacity)) UnsafeMemory.putByte(reasonOut + i, reason[i])
        return when (error) {
            is QuicError.ApplicationError -> QuichePeerClose.Application(QuicAppErrorCode(error.applicationCode), reason.size)
            is QuicTransportError -> QuichePeerClose.Transport(error, peerCloseFrame, reason.size)
            else -> error("a peer closes with a transport or an application error, not $error")
        }
    }

    override fun connLocalError(conn: QuicheConn): QuicError? = localError

    // --- Unreliable datagrams (RFC 9221) ---

    /** Records the last [configEnableDgram] call so tests can assert it was wired. */
    @Volatile var dgramEnabled: Boolean = false

    override fun configEnableDgram(
        config: QuicheConfig,
        enabled: Boolean,
        recvQueueLen: Long,
        sendQueueLen: Long,
    ) {
        dgramEnabled = enabled
    }

    /** When set, [connDgramSend] returns this instead of [bufLen] — e.g. -1 (QUICHE_ERR_DONE) or a real error. */
    @Volatile var connDgramSendResult: Int? = null

    /**
     * Like quiche's `dgram_send`: `INVALID_STATE` (-6) when the peer never advertised datagram support,
     * `BUFFER_TOO_SHORT` (-2) when the datagram is larger than [dgramMaxWritableBytes] *now*, otherwise
     * its length. [connDgramSendResult] overrides all of it.
     */
    override fun connDgramSend(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int {
        connDgramSendResult?.let { return it }
        val max = dgramMaxWritableBytes
        return when {
            max == NO_DATAGRAM_ROOM -> -6
            bufLen > max -> -2
            else -> bufLen
        }
    }

    /** What every datagram read answers once [dgramRecvSteps] and [dgramRecvSequence] are drained: nothing queued. */
    @Volatile var dgramRecvStep: StreamRecvStep = StreamRecvStep.error(StreamRecvStep.QUICHE_ERR_DONE_CODE)

    /** Drained first by a datagram read (as [connDgramRecvStep]); falls back to [dgramRecvStep] when empty. */
    val dgramRecvSteps: ArrayDeque<StreamRecvStep> = ArrayDeque()

    private fun nextDgramRecv(): StreamRecvStep = dgramRecvSteps.removeFirstOrNull() ?: dgramRecvStep

    override fun connDgramRecvStep(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): StreamRecvStep = nextDgramRecv()

    override fun connDgramRecv(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): StreamRecvResult = nextDgramRecv().toResult()

    /** Datagrams the stub's send queue holds, which [connDgramPurgeOutgoing] drops and reports. */
    @Volatile var dgramSendQueueLen: Int = 0

    override fun connDgramPurgeOutgoing(conn: QuicheConn): Int = dgramSendQueueLen.also { dgramSendQueueLen = 0 }

    override fun connDgramSendQueueLen(conn: QuicheConn): Int = dgramSendQueueLen

    /** Datagrams the stub's receive queue holds. */
    @Volatile var dgramRecvQueueLen: Int = 0

    override fun connDgramRecvQueueLen(conn: QuicheConn): Int = dgramRecvQueueLen

    @Volatile var hasReadableDgram: Boolean = false

    override fun hasReadableDgram(conn: QuicheConn) = hasReadableDgram

    /** The payload one datagram may carry, or [NO_DATAGRAM_ROOM] when the peer never advertised datagrams. */
    @Volatile var dgramMaxWritableBytes: Int = NO_DATAGRAM_ROOM

    override fun connDgramMaxWritableBytes(conn: QuicheConn) = dgramMaxWritableBytes

    override fun connIsEstablished(conn: QuicheConn) = established

    /** The one protocol the stub's handshake settles on, once it has completed; nothing before. */
    override fun connApplicationProto(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int {
        if (!established) return 0
        STUB_PROTOCOL.forEachIndexed { i, c -> UnsafeMemory.putByte(buf + i, c.code.toByte()) }
        return STUB_PROTOCOL.length
    }

    // A stub's handshake confirms the moment it completes, as a server's does.
    override fun connIsHandshakeConfirmed(conn: QuicheConn) = established && !withholdConfirmation

    // A stub never rekeys.
    override fun connInitiateKeyUpdate(conn: QuicheConn) = false

    override fun connKeyUpdates(conn: QuicheConn) = 0L

    /** When true, an established stub is never confirmed: the peer's HANDSHAKE_DONE does not arrive. */
    var withholdConfirmation = false

    /**
     * When true, [connIsClosed] also reports closed once [connClose] has been called, so a test's own
     * Close command closes the connection. Arming [closed] from the test thread instead races the driver
     * loop, which may still be finishing a wake and reach its own `connIsClosed` check first.
     */
    @Volatile var closesOnLocalClose = false

    override fun connIsClosed(conn: QuicheConn) = closed || (closesOnLocalClose && closeInitiated)

    /**
     * Draining once the close datagram of [emitOneDatagramOnClose] went out, as quiche drains once it sent its close, or
     * once [peerError] is set, as quiche drains once the peer's close arrived.
     */
    override fun connIsDraining(conn: QuicheConn) = closeDatagramEmitted || peerError != null

    /** When true, [connIsTimedOut] reports a timeout — drives the IdleTimeout close-reason fallback. */
    @Volatile var timedOut = false

    override fun connIsTimedOut(conn: QuicheConn) = timedOut

    /** No session is ever issued, offered or resumed: a full handshake with nothing to remember. */
    override fun connSetSession(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ) = 0

    override fun connSession(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ) = 0

    override fun connIsResumed(conn: QuicheConn) = false

    override fun connIsInEarlyData(conn: QuicheConn) = false

    /** Whether the stub's peer still owes an acknowledgement for stream data; nothing is owed until a test says so. */
    @Volatile var streamDataUnacknowledged = false

    override fun connStreamDataUnacknowledged(conn: QuicheConn) = streamDataUnacknowledged

    override fun connEarlyDataReason(conn: QuicheConn) = QuicEarlyDataReason.NO_SESSION_OFFERED

    override fun connResetStreamsOnEarlyDataReject(conn: QuicheConn) = Unit

    /** Controllable quiche timeout. Null (default) = "no quiche timer pending", so the keepalive deadline
     *  is the only thing that can wake the driver loop — see the keepalive driver tests. */
    @Volatile var connTimeout: Duration? = null

    override fun connTimeout(conn: QuicheConn): Duration? = connTimeout

    /** Counts timer fires the driver handed to quiche (i.e. NOT turned into a keepalive PING). */
    var onTimeoutCount = 0
        private set

    /** When set, a handed-to-quiche timer fire idle-closes the connection (mirrors quiche's idle timeout). */
    @Volatile var closeOnTimeout = false

    override fun connOnTimeout(conn: QuicheConn) {
        onTimeoutCount++
        if (closeOnTimeout) {
            closed = true
            // A close caused by the idle timer IS a timeout, so report it as one. Keeping these coupled
            // stops a test from configuring the incoherent pair quiche can never produce — "closed for
            // no stated reason" that nonetheless answers `connIsTimedOut() == true` — which would let a
            // close from some entirely different cause present itself as an idle timeout.
            timedOut = true
        }
    }

    /** Counts reactive-keepalive PINGs the driver scheduled, so tests can assert on them. */
    var ackElicitingCount = 0
        private set

    override fun connSendAckEliciting(conn: QuicheConn): Int {
        ackElicitingCount++
        return 0
    }

    /** No token is ever set, received, sent or proven: the stub's peer never issues NEW_TOKEN. */
    override fun connSetToken(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ) = 0

    override fun connTakeNewToken(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ) = -1 // QUICHE_ERR_DONE

    override fun connSendNewToken(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ) = 0

    override fun connSetPeerAddressValidated(conn: QuicheConn) = 0

    /** How many times [connProbeNow] was called. */
    @Volatile var probeNowCount = 0

    /** Invoked on every [connProbeNow]: a test queues the probe it would send. */
    @Volatile var onProbeNow: (() -> Unit)? = null

    /** Every initial RTT a config was given, in nanoseconds, oldest first. */
    val initialRtts = ArrayList<Long>()

    override fun configSetInitialRtt(
        config: QuicheConfig,
        nanos: Long,
    ) {
        initialRtts += nanos
    }

    /** Every PTO ceiling the connection was given, oldest first. */
    val ptoCeilings = ArrayList<PtoCeiling>()

    override fun connSetHandshakePtoCeiling(
        conn: QuicheConn,
        ceiling: PtoCeiling,
    ) {
        ptoCeilings += ceiling
    }

    /** Held while the last ceiling given is one: the stub takes no RTT sample that would release it. */
    override fun connHandshakePtoCeilingHeld(conn: QuicheConn) =
        when (ptoCeilings.lastOrNull()) {
            null, is PtoCeiling.None -> false
            is PtoCeiling.At, is PtoCeiling.Growing -> true
        }

    override fun connProbeNow(conn: QuicheConn): Int {
        probeNowCount++
        onProbeNow?.invoke()
        return 0
    }

    /** How many times [connRequeuePath] was called. */
    @Volatile var requeuePathCount = 0

    override fun connRequeuePath(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): Int {
        requeuePathCount++
        return 0
    }

    // Multipath: a stub connection did not agree on it, so every call is refused as quiche refuses it then.

    override fun configOfferMultipath(
        config: QuicheConfig,
        largest: MultipathId,
    ): Int = 0

    override fun connMaxPathId(conn: QuicheConn): PathIdLimit = PathIdLimit.Without

    override fun connScidsLeftOnPath(
        conn: QuicheConn,
        path: MultipathId,
    ): Long = 0L

    override fun connNewScidOnPath(
        conn: QuicheConn,
        path: MultipathId,
        scidAddr: Long,
        scidLen: Int,
        resetTokenAddr: Long,
    ): QuicheNumber = QuicheNumber(QUICHE_ERR_INVALID_STATE.toLong())

    override fun connOpenPath(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
        initialRttNanos: Long,
    ): PathOpening = PathOpening(QUICHE_ERR_INVALID_STATE.toLong())

    override fun connCarryOnPath(
        conn: QuicheConn,
        order: CarryOrder,
    ): Int = QUICHE_ERR_INVALID_STATE

    override fun connAbandonPath(
        conn: QuicheConn,
        path: MultipathId,
        errorCode: Long,
    ): Int = QUICHE_ERR_INVALID_STATE

    override fun connSetPathWish(
        conn: QuicheConn,
        path: MultipathId,
        wish: PathWish,
    ): Int = QUICHE_ERR_INVALID_STATE

    override fun connAnswerWhereAsked(conn: QuicheConn): Int = QUICHE_ERR_INVALID_STATE

    override fun connPaths(
        conn: QuicheConn,
        out: Long,
        maxPaths: Int,
    ): Int = 0

    /** What [connPathState] answers. */
    var pathStanding: PathStanding = PathStanding.Validated

    override fun connPathState(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): Int = pathStanding.number

    /** The local sockaddr of every [connRetirePathDcid] call, in order: which path's id the driver retired. */
    val retiredPaths: MutableList<Long> = mutableListOf()

    override fun connRetirePathDcid(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): Int {
        retiredPaths += localAddr
        return 0
    }

    /**
     * Every [QuicError] the driver handed to [connClose], in order — i.e. what would have gone onto the
     * wire. A test that closes with a reason quiche cannot carry (no transport code) asserts here that the
     * frame carried NO_ERROR rather than the code's `-1` reinterpreted as `u64`.
     */
    val closeErrors = mutableListOf<QuicError>()

    override fun connClose(
        conn: QuicheConn,
        error: QuicError,
        reasonAddr: Long,
        reasonLen: Int,
    ): Int {
        closeErrors += error
        if (connCloseResult != 0) return connCloseResult
        closeInitiated = true
        return 0
    }

    /**
     * What [connClose] returns. `0` (accepted) by default; `QUICHE_ERR_DONE` models quiche declining
     * because the connection is already closing for a reason it recorded itself — the close is then
     * still listed in [closeErrors] (it was asked for) but initiates nothing.
     */
    @Volatile var connCloseResult: Int = 0

    // --- Server (no-ops) ---
    override fun configLoadCertChainFromPemFile(
        config: QuicheConfig,
        pathAddr: Long,
    ) = 0

    override fun configLoadPrivKeyFromPemFile(
        config: QuicheConfig,
        pathAddr: Long,
    ) = 0

    override fun configTrustOwnRoots(
        config: QuicheConfig,
        pemAddr: Long,
        pemLen: Int,
    ): Int = 0

    override fun configPinPeerKeys(
        config: QuicheConfig,
        hashesAddr: Long,
        count: Int,
        ownCertificateAlone: Boolean,
    ): Boolean = count > 0

    override fun configSkipServerName(config: QuicheConfig) = Unit

    override fun connPeerRefusal(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int = 0

    override fun configUsePemIdentity(
        config: QuicheConfig,
        chainAddr: Long,
        chainLen: Int,
        keyAddr: Long,
        keyLen: Int,
    ) = 0

    override fun configUsePkcs12Identity(
        config: QuicheConfig,
        storeAddr: Long,
        storeLen: Int,
        passwordAddr: Long,
    ) = 0

    override fun configLoadVerifyLocationsFromFile(
        config: QuicheConfig,
        pathAddr: Long,
    ) = 0

    override fun configLoadVerifyLocationsFromDirectory(
        config: QuicheConfig,
        pathAddr: Long,
    ) = 0

    override fun headerInfo(
        buf: Long,
        bufLen: Int,
        dcil: Int,
        versionOut: Long,
        typeOut: Long,
        scidOut: Long,
        scidLenOut: Long,
        dcidOut: Long,
        dcidLenOut: Long,
        tokenOut: Long,
        tokenLenOut: Long,
    ) = 0

    override fun accept(
        scidAddr: Long,
        scidLen: Int,
        odcidAddr: Long,
        odcidLen: Int,
        localAddr: Long,
        localAddrLen: Int,
        peerAddr: Long,
        peerAddrLen: Int,
        config: QuicheConfig,
    ) = QuicheAccept.of(1L)

    override fun retry(
        scidAddr: Long,
        scidLen: Int,
        dcidAddr: Long,
        dcidLen: Int,
        newScidAddr: Long,
        newScidLen: Int,
        tokenAddr: Long,
        tokenLen: Int,
        version: Int,
        outAddr: Long,
        outLen: Int,
    ) = 0

    override fun negotiateVersion(
        scidAddr: Long,
        scidLen: Int,
        dcidAddr: Long,
        dcidLen: Int,
        outAddr: Long,
        outLen: Int,
    ) = 0

    override fun refuse(
        scidAddr: Long,
        scidLen: Int,
        dcidAddr: Long,
        dcidLen: Int,
        version: Int,
        errorCode: Long,
        outAddr: Long,
        outLen: Int,
    ) = 0

    // --- Stream iteration ---

    /**
     * Stream IDs quiche reports as readable. Unlike [writableStreams] this is **not** consumed by a
     * poll: each [connReadable] takes a snapshot, mirroring real quiche, where a stream stays in
     * `readable()` until the application drains it. The driver polls it once per `afterCommand` (to
     * signal/accept streams) and once more at teardown (to drain quiche's remaining bytes into the
     * slots — the #318 fix), and both sweeps must see the same stream. Empty ⇒ exhausted iterator,
     * the stub's original behaviour.
     */
    val readableStreams: ArrayDeque<Long> = ArrayDeque()

    /**
     * Stream IDs reported readable in addition to [readableStreams], replaced as one immutable list, so a test
     * may change it while the driver loop runs; [readableStreams] may only be changed before the driver starts.
     */
    val readableWhileRunning = AtomicReference<List<Long>>(emptyList())

    private var readableSnapshot: ArrayDeque<Long> = ArrayDeque()

    override fun connReadable(conn: QuicheConn): QuicheStreamIter {
        val whileRunning = readableWhileRunning.load()
        if (readableStreams.isEmpty() && whileRunning.isEmpty()) return QuicheStreamIter(0L)
        readableSnapshot = ArrayDeque(readableStreams + whileRunning)
        return QuicheStreamIter(READABLE_ITER)
    }

    /**
     * Stream IDs to report as writable on the next [connWritable] poll, drained by [streamIterNext].
     * The driver calls `connWritable` once per `afterCommand` and drains the iterator, so a test arms
     * this right before triggering one command to fire exactly one `writableSignal` wakeup. Non-empty
     * ⇒ [connWritable] returns a live iterator handle ([WRITABLE_ITER]).
     */
    val writableStreams: ArrayDeque<Long> = ArrayDeque()

    override fun connWritable(conn: QuicheConn) = if (writableStreams.isEmpty()) QuicheStreamIter(0L) else QuicheStreamIter(WRITABLE_ITER)

    /** Hands out [writableStreams] one at a time, as quiche hands out its writable marks. */
    override fun connStreamWritableNext(conn: QuicheConn): Long = writableStreams.removeFirstOrNull() ?: -1L

    // The handle tells the two iterators apart, so a test can arm both without their ids crossing over.
    override fun streamIterNext(iter: QuicheStreamIter): QuicStreamId? =
        when (iter.handle) {
            READABLE_ITER -> readableSnapshot.removeFirstOrNull()
            else -> writableStreams.removeFirstOrNull()
        }?.let { QuicStreamId(it) }

    override fun streamIterFree(iter: QuicheStreamIter) {}

    // --- Helpers ---
    override fun recvInfoNew(
        fromAddr: Long,
        fromAddrLen: Int,
        toAddr: Long,
        toAddrLen: Int,
    ): QuicheRecvInfo {
        // A range of its own, apart from the recv_infos tests make by hand, so each path's can be told apart.
        recvInfosMade++
        return QuicheRecvInfo(STUB_RECV_INFO_BASE + recvInfosMade)
    }

    override fun recvInfoFree(info: QuicheRecvInfo) {}

    override fun sendInfoNew() = QuicheSendInfo(1L)

    override fun sendInfoAtNanos(info: QuicheSendInfo): Long = sendStamp.now().value

    override fun sendInfoFree(info: QuicheSendInfo) {}

    override fun sendInfoToAddr(info: QuicheSendInfo) = 0L

    override fun sendInfoToAddrLen(info: QuicheSendInfo) = 0

    /**
     * Scripted [sendInfoFromAddr] queue, drained one value per call in FIFO order. **Empty by
     * default**, so every existing test keeps the `0L` answer it has always had.
     */
    val sendInfoFromAddrQueue: ArrayDeque<Long> = ArrayDeque()

    override fun sendInfoFromAddr(info: QuicheSendInfo) = sendInfoFromAddrQueue.removeFirstOrNull() ?: 0L

    override fun sendInfoFromAddrLen(info: QuicheSendInfo) = 0

    /**
     * Synthetic sockaddr decoding: native pointer → UDP port, for the pointers a test has actually
     * minted. **Empty by default**, so every existing test keeps the `family = 0` answer it has always
     * had and [decodePeerKey] keeps returning `PeerKey.Unknown` — this stub decodes no real memory
     * and must not pretend to.
     *
     * A migration test registers the sockaddrs it made up ([registerSockAddr]) so the primary path and
     * each probed path get **distinct** [PeerKey]s. Without that they all collide on the zero key, the
     * probed path silently overwrites the primary in the driver's `paths` map, and a teardown assertion
     * would be measuring the wrong entry.
     */
    private val sockAddrPorts = mutableMapOf<Long, Int>()

    /** The IPv4 address each registered sockaddr carries — [STUB_SOCKADDR_V4] unless registered otherwise. */
    private val sockAddrHosts = mutableMapOf<Long, Long>()

    /**
     * Declare that the sockaddr at [addr] is `[v4]:[port]` — `127.0.0.1` by default; another address
     * is another link as the driver sees it. See [sockAddrPorts].
     */
    fun registerSockAddr(
        addr: Long,
        port: Int,
        v4: Long = STUB_SOCKADDR_V4,
    ) {
        sockAddrPorts[addr] = port
        sockAddrHosts[addr] = v4
    }

    override fun sockAddrFamily(addr: Long) = if (addr in sockAddrPorts) 4 else 0

    override fun sockAddrPort(addr: Long) = sockAddrPorts[addr] ?: 0

    override fun sockAddrV4(addr: Long) = sockAddrHosts[addr] ?: 0L

    override fun sockAddrV6Hi(addr: Long) = 0L

    override fun sockAddrV6Lo(addr: Long) = 0L

    // --- Path migration ---

    /**
     * Scripted [ProbeOutcome] queue, drained one outcome per [connProbePath] call in FIFO order.
     * Falls back to a fresh [ProbeOutcome.Probed] once drained, whose sequence number comes from
     * [nextProbeDcidSeq] — so an unscripted test keeps the success it has always had, and now also
     * gets a *distinct*, inspectable connection ID per probe.
     */
    val connProbeOutcomes: ArrayDeque<ProbeOutcome> = ArrayDeque()

    /**
     * The sequence number the next unscripted [connProbePath] hands out; incremented after each.
     *
     * Starts at 1, because 0 is the initial destination CID the connection is already living on
     * (RFC 9000 §5.1.1) — quiche's `lowest_available_dcid_seq()` can never hand it out again, and a
     * stub that did would let a test pass while the driver retired the id it was still using.
     */
    @Volatile var nextProbeDcidSeq = 1L

    /**
     * Every destination CID quiche has **linked to a path** and not yet been asked to retire — the
     * stub's mirror of `ids.dcids[seq].path_id`, and the direct measurement of the #447 leak.
     *
     * [connProbePath] links one (`create_path_on_client` → `link_dcid_to_path_id`), [connRetireDcid]
     * unlinks it, and nothing else touches it — exactly as in quiche, where `on_failed_validation()`
     * leaves `active_dcid_seq` untouched. A driver that abandons a path without retiring its id
     * leaves that id here forever, one per failed migration, which is what
     * `NoSpareConnectionId`-for-the-rest-of-the-connection looks like from the inside.
     *
     * Sequence 0 is present from construction: the connection is using the initial CID from the
     * moment it exists.
     */
    val linkedDcidSeqs: MutableSet<Long> = mutableSetOf(0L)

    /**
     * Which destination CID each probed path holds, keyed by the local sockaddr pointer the path was
     * probed with — the stub's `path.active_dcid_seq`. [connMigrate] reads it so that migrating to a
     * path reports the id that path is *actually* using, which is what quiche 0.29 does
     * (`migrate()` on an existing path returns `path.active_dcid_seq`, the one `probe_path` linked).
     */
    private val pathDcidSeqs = mutableMapOf<Long, Long>()

    override fun connProbePath(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): ProbeOutcome {
        probedSockAddrs += localAddr
        connProbeOutcomes.removeFirstOrNull()?.let { scripted ->
            if (scripted is ProbeOutcome.Probed) {
                linkedDcidSeqs += scripted.dcidSeq
                pathDcidSeqs[localAddr] = scripted.dcidSeq
            }
            return scripted
        }
        // Mirror quiche's `probe_path` on a path it already has: it requests a new challenge and
        // answers the id the path holds — linking none — or INVALID_STATE once that id is retired.
        pathDcidSeqs[localAddr]?.let { held ->
            return if (held in linkedDcidSeqs) ProbeOutcome.Probed(held) else ProbeOutcome.Rejected(QUICHE_ERR_INVALID_STATE)
        }
        // A new path: quiche links a spare to it (create_path_on_client → link_dcid_to_path_id). Only a
        // probe that creates a path consumes an id; every failure in there returns before the link.
        val seq = nextProbeDcidSeq++
        linkedDcidSeqs += seq
        pathDcidSeqs[localAddr] = seq
        return ProbeOutcome.Probed(seq)
    }

    /** The initial RTT of every [connProbePathWith] call, in order. */
    val probeInitialRtts: MutableList<Long> = mutableListOf()

    override fun connProbePathWith(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
        initialRttNanos: Long,
    ): ProbeOutcome {
        probeInitialRtts += initialRttNanos
        return connProbePath(conn, localAddr, localLen, peerAddr, peerLen)
    }

    /** The local sockaddr of every [connProbePath] call, in order — which path each probe named. */
    val probedSockAddrs: MutableList<Long> = mutableListOf()

    override fun connNewScid(
        conn: QuicheConn,
        scidAddr: Long,
        scidLen: Int,
        resetTokenAddr: Long,
        retireIfNeeded: Boolean,
        seqOut: Long,
    ): Int {
        newScidCalls++
        // Mirror real quiche: a successful issue consumes one unit of the peer-granted capacity.
        if (scidsLeft > 0L) scidsLeft--
        // quiche numbers the ids it takes 1, 2, … after the handshake id; keep the bytes so a scripted
        // retirement can hand the driver back the very id it issued.
        if (scidLen == QUIC_ISSUED_CONN_ID_LEN) issuedScids += ByteArray(scidLen) { UnsafeMemory.getByte(scidAddr + it) }
        return 0
    }

    /** The bytes of every id [connNewScid] took, in order: index `n` holds the id quiche numbered `n + 1`. */
    val issuedScids: MutableList<ByteArray> = mutableListOf()

    /**
     * Scripted [MigrateOutcome] queue, drained one outcome per [connMigrate] call in FIFO order.
     * **Empty by default**: an unscripted migration reports the sequence number [connProbePath]
     * linked to *that* path, because that is what quiche answers and a stub that invented a
     * different one would make the driver retire an id the connection is still using.
     *
     * Script it to model a [MigrateOutcome.Rejected], or a path whose probed id was retired before the
     * migration (by the core, or by the peer's Retire Prior To), which quiche relinks to its lowest spare.
     */
    val connMigrateOutcomes: ArrayDeque<MigrateOutcome> = ArrayDeque()

    override fun connMigrate(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): MigrateOutcome {
        val outcome =
            connMigrateOutcomes.removeFirstOrNull()
                ?: MigrateOutcome.Migrated(pathDcidSeqs[localAddr] ?: INITIAL_DCID_SEQ)
        // Mirror quiche: a successful migrate onto a path with no destination CID links one to it
        // (`link_dcid_to_path_id` + `path.active_dcid_seq = Some(..)`). Normally the id is the one
        // probe_path already linked, so this is idempotent; a script that reports a different one
        // models a path whose probed id was already retired, so quiche linked a spare instead.
        if (outcome is MigrateOutcome.Migrated) {
            linkedDcidSeqs += outcome.dcidSeq
            pathDcidSeqs[localAddr] = outcome.dcidSeq
        }
        return outcome
    }

    /** Records every [connRetireDcid] call's [dcidSeq], so tests can assert what the driver retired. */
    val retiredDcids: MutableList<Long> = mutableListOf()

    @Volatile var connRetireDcidResult: Int = 0

    override fun connRetireDcid(
        conn: QuicheConn,
        dcidSeq: Long,
    ): Int {
        retiredDcids += dcidSeq
        // Mirror quiche's `retire_dcid`: the id is removed from the table and unlinked from whatever
        // path held it. A refusal (connRetireDcidResult < 0) changes nothing, as in quiche, where the
        // OutOfIdentifiers guard returns before touching `ids`.
        if (connRetireDcidResult >= 0) linkedDcidSeqs -= dcidSeq
        return connRetireDcidResult
    }

    override fun connMigrateSource(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        seqOut: Long,
    ) = 0

    /**
     * Scripted `quiche_conn_path_stats`, one entry per path in quiche's own slab order — index 0 is the
     * path the connection opened with. Empty (the default) means **no path stats bound at all**: `connPathStats`
     * answers null and the path-validation budget lands in its RFC 9000 §8.2.4 `kInitialRtt` branch.
     *
     * Set it to drive the #574 liveness sampler by hand — the counters it reads are exactly these, so a
     * run of unanswered loss-detection expiries becomes a list assignment rather than a dead network.
     */
    @Volatile var pathStats: List<QuicPathStats> = emptyList()

    override fun connStats(conn: QuicheConn): QuicConnStats? =
        if (pathStats.isEmpty()) {
            null
        } else {
            QuicConnStats(
                recv = 0,
                sent = 0,
                lost = 0,
                spuriousLost = 0,
                retrans = 0,
                sentBytes = 0,
                recvBytes = 0,
                ackedBytes = 0,
                lostBytes = 0,
                streamRetransBytes = 0,
                dgramRecv = 0,
                dgramSent = 0,
                pathsCount = pathStats.size.toLong(),
            )
        }

    /** What [connRecvGaps] reports: set by a test that scripts receive-side gaps. */
    @Volatile var recvGaps = 0L

    override fun connRecvGaps(conn: QuicheConn): Long = recvGaps

    override fun connSkippedNumbers(conn: QuicheConn): Long = 0L

    override fun connRecvRoom(conn: QuicheConn): Long = Long.MAX_VALUE

    /** What [connStreamSendCount] reports per stream: written, sent, acked; absent for a stream the stub holds nothing of. */
    val streamSendCounts = HashMap<Long, LongArray>()

    override fun connStreamSendCount(
        conn: QuicheConn,
        stream: Long,
        which: Int,
    ): Long = streamSendCounts[stream]?.getOrNull(which) ?: NO_STREAM_COUNT

    /** Whether the scripted peer acknowledges what it is sent: more of it at each look, as one that answers does. */
    var peerAcknowledges = true
    private var acked = 0L

    /** The packet numbers [connPathAnswers] reports: the next one, and one past the largest acknowledged, past the next one while [peerAcknowledges]. */
    var nextPacket = 0L
    var answeredTo = 0L

    override fun connPathAnswers(
        conn: QuicheConn,
        which: Int,
    ): Long =
        when {
            which == PATH_NEXT_NUMBER -> nextPacket
            peerAcknowledges -> nextPacket + 1
            else -> answeredTo
        }

    override fun connAckedBytes(conn: QuicheConn): Long {
        if (peerAcknowledges) acked++
        return acked
    }

    /** The scripted path stats' counters, summed (0 when none are scripted, like an unbound stats FFI). */
    override fun connLossEvidence(conn: QuicheConn): Long = pathStats.sumOf { it.lost + it.retrans }

    override fun connPathStats(
        conn: QuicheConn,
        pathIdx: Long,
    ): QuicPathStats? = pathStats.getOrNull(pathIdx.toInt())

    /**
     * Spare destination connection ids the peer has issued (`quiche_conn_available_dcids`).
     *
     * **0 by default, on purpose** — that is what real quiche reports until the peer sends
     * NEW_CONNECTION_ID, and it is why a migration bails at the DCID guard before it ever
     * probes. A test that wants to reach the probe has to say the peer issued one, exactly as a
     * real peer would have to.
     */
    @Volatile var availableDcids = 0L

    override fun connAvailableDcids(conn: QuicheConn) = availableDcids

    /**
     * Keyed to [established] rather than hardcoded, because that is what the real accessor is keyed to:
     * `quiche_conn_peer_transport_params` returns false until the handshake has processed the peer's
     * parameters. A stub that always answered "negotiated" would let a driver test pass a peer check the
     * real connection would still be waiting on.
     *
     * The negotiated values mirror this module's own defaults so a driver test reads plausible numbers;
     * A migration dispatches on [PeerTransportParams.Negotiated.disableActiveMigration] and on
     * [PeerTransportParams.Negotiated.activeConnIdLimit], which bounds the paths a peer that frees none can hold.
     */
    @Volatile var peerDisablesActiveMigration = false

    /** The peer's `active_connection_id_limit`: this module's default, so existing tests move as often as they like. */
    @Volatile var peerActiveConnIdLimit = 8L

    override fun connPeerTransportParams(conn: QuicheConn): PeerTransportParams =
        if (!established) {
            PeerTransportParams.NotYetNegotiated
        } else {
            PeerTransportParams.Negotiated(
                maxIdleTimeoutMillis = 10_000,
                maxUdpPayloadSize = 1350,
                initialMaxData = 10 * 1024 * 1024,
                initialMaxStreamDataBidiLocal = 1024 * 1024,
                initialMaxStreamDataBidiRemote = 1024 * 1024,
                initialMaxStreamDataUni = 1024 * 1024,
                initialMaxStreamsBidi = 100,
                initialMaxStreamsUni = 100,
                ackDelayExponent = 3,
                maxAckDelayMillis = 25,
                disableActiveMigration = peerDisablesActiveMigration,
                activeConnIdLimit = peerActiveConnIdLimit,
                maxDatagramFrameSize = -1,
            )
        }

    /**
     * Source-CID capacity the peer still allows us (`quiche_conn_scids_left`). **0 by default** — the
     * historical answer, keeping `issueSpareCids` a no-op in every existing test. A replenishment test
     * sets it and the stub then behaves like real quiche: each successful [connNewScid] consumes one.
     */
    @Volatile var scidsLeft = 0L

    /** Every [connNewScid] call, successful or not — how a test measures SCID issuance. */
    @Volatile var newScidCalls = 0
        private set

    override fun connScidsLeft(conn: QuicheConn) = scidsLeft

    /**
     * How many source CIDs the peer has retired (`quiche_conn_retired_scids`). **0 by default**, so a
     * test that has not scripted a retirement never reaches [connDrainRetiredScids] — the same
     * "historical answer" shape as [scidsLeft].
     */
    @Volatile var retiredScidCount = 0

    /** Every [connDrainRetiredScids] call — how a test proves the driver drains only when it must. */
    @Volatile var drainRetiredScidCalls = 0
        private set

    /** The `maxIds` of the last [connDrainRetiredScids] call — proves the buffer was sized from the count. */
    @Volatile var lastDrainCapacity = -1
        private set

    override fun connRetiredScids(conn: QuicheConn) = retiredScidCount

    /**
     * Writes the ids [peerRetires] queued into [out], one slot of [RETIRED_SCID_SLOT_BYTES] each (a length byte
     * then the id), as quiche's iterator does, and reports how many it wrote. The real backends' bytes are
     * covered by `RetiredScidDrainTests` against real quiche over a real migration.
     */
    override fun connDrainRetiredScids(
        conn: QuicheConn,
        out: Long,
        maxIds: Int,
    ): Int {
        drainRetiredScidCalls++
        lastDrainCapacity = maxIds
        retiredScidCount = 0
        val written = minOf(pendingRetiredScids.size, maxIds)
        repeat(written) { slot ->
            val id = pendingRetiredScids.removeFirst()
            val at = out + slot.toLong() * RETIRED_SCID_SLOT_BYTES
            UnsafeMemory.putByte(at, id.size.toByte())
            id.forEachIndexed { i, b -> UnsafeMemory.putByte(at + 1 + i, b) }
        }
        pendingRetiredScids.clear()
        return written
    }

    private val pendingRetiredScids = ArrayDeque<ByteArray>()

    /**
     * The peer retires our ids [seqs] (RETIRE_CONNECTION_ID): sequence 0 is the handshake id, which no
     * [connNewScid] issued, and `n` the id the `n`-th one did. The next [connDrainRetiredScids] yields them.
     */
    fun peerRetires(vararg seqs: Int) {
        for (seq in seqs) pendingRetiredScids.addLast(if (seq == 0) STUB_HANDSHAKE_SCID else issuedScids[seq - 1])
        retiredScidCount = pendingRetiredScids.size
    }

    /**
     * How many source CIDs quiche considers active (`quiche_conn_active_scids`). **0 by default** —
     * the [QuicheApi] "unbound backend" answer, which is what every existing test relies on: with 0
     * the driver publishes no routing projection at all.
     */
    @Volatile var activeScidCount = 0

    /** Every [connActiveScids] call — how a test measures the per-wake cost of the projection. */
    @Volatile var activeScidCalls = 0
        private set

    /**
     * What [connReadSourceIds] reports it yielded. **0 by default**, matching the interface default a
     * backend with no binding gives — which is also the half-bound case the driver must refuse to
     * publish, since an empty set would unroute the whole connection.
     */
    @Volatile var sourceIdsYielded = 0

    /** Every [connReadSourceIds] call — proves the read happens only when the trigger says to. */
    @Volatile var readSourceIdCalls = 0
        private set

    override fun connActiveScids(conn: QuicheConn): Int {
        activeScidCalls++
        return activeScidCount
    }

    /**
     * Reports a count and writes **nothing**, for the reason [connDrainRetiredScids] does: this stub
     * decodes no real memory, and filling the driver's buffer with fabricated connection IDs would be
     * a lie dressed as coverage. What it models is the *policy* — when the driver reads, and what it
     * does with a count that disagrees with [connActiveScids].
     *
     * The bytes are covered where they mean something: `ConnectionIdSlotDecodeTests` against a
     * hand-built buffer, and `SourceIdReadbackTestSuite` against real quiche on every platform.
     */
    override fun connReadSourceIds(
        conn: QuicheConn,
        out: Long,
        maxIds: Int,
    ): Int {
        readSourceIdCalls++
        return sourceIdsYielded
    }

    /**
     * Scripted `quiche_conn_path_event_next` queue, drained one event per call in FIFO order.
     *
     * **Empty by default**, so [connPathEventNext] answers `null` — "no events" — exactly as it always
     * has, and no existing driver test sees a path event appear.
     */
    val pathEvents: ArrayDeque<StubPathEvent> = ArrayDeque()

    override fun connPathEventNext(
        conn: QuicheConn,
        localOut: Long,
        localLenOut: Long,
        peerOut: Long,
        peerLenOut: Long,
    ): QuichePathEventType? {
        val event = pathEvents.removeFirstOrNull() ?: return null
        // Real quiche fills the caller's out-buffer with the event's local sockaddr, and the driver then
        // decodes THAT pointer to find which path the event is about. Model it by registering the
        // out-pointer under the event's port, so `decodePeerKey(localOut)` yields the same PeerKey the
        // probed path was opened with. Writing bytes would be a lie — this stub decodes no real memory.
        registerSockAddr(localOut, event.localPort, event.localV4)
        return event.type
    }

    private companion object {
        /**
         * RFC 9000 §5.1.1's initial destination CID sequence. The answer for a `connMigrate` naming a
         * local address that was never probed — a migrate onto the path the connection already lives
         * on, which is the only way to reach it.
         */
        const val INITIAL_DCID_SEQ = 0L

        /** Live-iterator handles: distinct so [streamIterNext] knows which queue it is draining. */
        const val READABLE_ITER = 2L
        const val WRITABLE_ITER = 1L

        /** RFC 9000 §10.3: a stateless reset token is 16 bytes. */
        const val RESET_TOKEN_BYTES = 16
    }
}

/** The handshake id [StubQuicheApi.peerRetires] hands back for sequence 0: no [StubQuicheApi.connNewScid] issued it. */
private val STUB_HANDSHAKE_SCID = ByteArray(QUIC_ISSUED_CONN_ID_LEN) { 0x5A }

/** First handle of the recv_infos [StubQuicheApi.recvInfoNew] makes. */
private const val STUB_PROTOCOL = "stub"
private const val STUB_RECV_INFO_BASE = 1_000L

/** The v4 address (127.0.0.1) a registered synthetic sockaddr claims unless it is registered with another. */
internal const val STUB_SOCKADDR_V4 = 0x7F000001L

/**
 * One entry in [StubQuicheApi.pathEvents]: what quiche reports, and for which local port.
 *
 * [localPort] is how the event is tied to a path — it is what the stub decodes back out of the
 * driver's out-buffer, so it must match the port the path's sockaddr was registered under.
 */
internal class StubPathEvent(
    val type: QuichePathEventType,
    val localPort: Int,
    /** The IPv4 address of the event's local sockaddr, as [StubQuicheApi.registerSockAddr] takes it. */
    val localV4: Long = STUB_SOCKADDR_V4,
)

/** The [QuicheApi] answer of the interface's own receive calls, for this step. */
private fun StreamRecvStep.toResult(): StreamRecvResult =
    fold(
        more = { StreamRecvResult.Data(it, false) },
        last = { StreamRecvResult.Data(it, true) },
        nothingYet = { StreamRecvResult.Done },
        gone = { StreamRecvResult.ConnectionGone },
        reset = { StreamRecvResult.Reset(it) },
        error = { StreamRecvResult.Error(it) },
    )
