package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseFrameType
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStreamId
import dalvik.annotation.optimization.FastNative
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * JNI-based quiche bindings for JDK < 21.
 *
 * Value classes are unwrapped at the JNI boundary — the `external` functions
 * use raw [Long] since JNI doesn't understand Kotlin inline classes.
 * The public API uses [QuicheConfig], [QuicheConn], etc. for type safety.
 *
 * On JDK 21+, shadowed by FFM implementation via multi-release JAR.
 */
internal object JniQuicheApi : QuicheApi {
    init {
        NativeLibLoader.load()
    }

    // --- Config ---
    override fun configNew(version: Int): QuicheConfig = QuicheConfig(nConfigNew(version))

    override fun configFree(config: QuicheConfig) = nConfigFree(config.handle)

    override fun configSetApplicationProtos(
        config: QuicheConfig,
        protosAddr: Long,
        protosLen: Int,
    ): Int = nConfigSetApplicationProtos(config.handle, protosAddr, protosLen)

    override fun configSetMaxIdleTimeout(
        config: QuicheConfig,
        timeout: Long,
    ) = nConfigSetMaxIdleTimeout(config.handle, timeout)

    override fun configSetMaxRecvUdpPayloadSize(
        config: QuicheConfig,
        size: Long,
    ) = nConfigSetMaxRecvUdpPayloadSize(config.handle, size)

    override fun configSetMaxSendUdpPayloadSize(
        config: QuicheConfig,
        size: Long,
    ) = nConfigSetMaxSendUdpPayloadSize(config.handle, size)

    override fun configSetInitialMaxData(
        config: QuicheConfig,
        v: Long,
    ) = nConfigSetInitialMaxData(config.handle, v)

    override fun configSetInitialMaxStreamDataBidiLocal(
        config: QuicheConfig,
        v: Long,
    ) = nConfigSetInitialMaxStreamDataBidiLocal(config.handle, v)

    override fun configSetInitialMaxStreamDataBidiRemote(
        config: QuicheConfig,
        v: Long,
    ) = nConfigSetInitialMaxStreamDataBidiRemote(config.handle, v)

    override fun configSetInitialMaxStreamDataUni(
        config: QuicheConfig,
        v: Long,
    ) = nConfigSetInitialMaxStreamDataUni(config.handle, v)

    override fun configSetInitialMaxStreamsBidi(
        config: QuicheConfig,
        v: Long,
    ) = nConfigSetInitialMaxStreamsBidi(config.handle, v)

    override fun configSetInitialMaxStreamsUni(
        config: QuicheConfig,
        v: Long,
    ) = nConfigSetInitialMaxStreamsUni(config.handle, v)

    override fun configSetDisableActiveMigration(
        config: QuicheConfig,
        v: Boolean,
    ) = nConfigSetDisableActiveMigration(config.handle, v)

    override fun configSetActiveConnectionIdLimit(
        config: QuicheConfig,
        v: Long,
    ) = nConfigSetActiveConnectionIdLimit(config.handle, v)

    override fun configVerifyPeer(
        config: QuicheConfig,
        v: Boolean,
    ) = nConfigVerifyPeer(config.handle, v)

    override fun configTrustOwnRoots(
        config: QuicheConfig,
        pemAddr: Long,
        pemLen: Int,
    ): Int = nConfigTrustOwnRoots(config.handle, pemAddr, pemLen)

    override fun configPinPeerKeys(
        config: QuicheConfig,
        hashesAddr: Long,
        count: Int,
        ownCertificateAlone: Boolean,
    ): Boolean = nConfigPinPeerKeys(config.handle, hashesAddr, count, ownCertificateAlone)

    override fun configSkipServerName(config: QuicheConfig) = nConfigSkipServerName(config.handle)

    override fun configRequireClientCert(config: QuicheConfig): Boolean =
        try {
            nConfigRequireClientCert(config.handle)
        } catch (_: UnsatisfiedLinkError) {
            // A separately packaged older JNI shim lacks this entry point.
            false
        }

    override fun configCollectClientChainUnjudged(
        config: QuicheConfig,
        require: Boolean,
    ): Boolean =
        try {
            nConfigCollectClientChainUnjudged(config.handle, require)
        } catch (_: UnsatisfiedLinkError) {
            // A separately packaged older JNI shim lacks this entry point.
            false
        }

    override fun configEnablePacing(
        config: QuicheConfig,
        v: Boolean,
    ) = nConfigEnablePacing(config.handle, v)

    override fun configSetMaxPacingRate(
        config: QuicheConfig,
        v: Long,
    ) = nConfigSetMaxPacingRate(config.handle, v)

    override fun configSetCcAlgorithm(
        config: QuicheConfig,
        algo: Int,
    ) = nConfigSetCcAlgorithm(config.handle, algo)

    override fun configEnableHystart(
        config: QuicheConfig,
        v: Boolean,
    ) = nConfigEnableHystart(config.handle, v)

    override fun configSetInitialCongestionWindowPackets(
        config: QuicheConfig,
        packets: Long,
    ) = nConfigSetInitialCongestionWindowPackets(config.handle, packets)

    override fun configSetMaxConnectionWindow(
        config: QuicheConfig,
        v: Long,
    ) = nConfigSetMaxConnectionWindow(config.handle, v)

    override fun configSetMaxStreamWindow(
        config: QuicheConfig,
        v: Long,
    ) = nConfigSetMaxStreamWindow(config.handle, v)

    override fun configDiscoverPmtu(
        config: QuicheConfig,
        v: Boolean,
    ) = nConfigDiscoverPmtu(config.handle, v)

    override fun configEnableEarlyData(config: QuicheConfig) = nConfigEnableEarlyData(config.handle)

    override fun configSetTicketKey(
        config: QuicheConfig,
        keyAddr: Long,
        keyLen: Int,
    ): Int = nConfigSetTicketKey(config.handle, keyAddr, keyLen)

    override fun configSetStatelessResetToken(
        config: QuicheConfig,
        tokenAddr: Long,
    ) = nConfigSetStatelessResetToken(config.handle, tokenAddr)

    override fun configGrease(
        config: QuicheConfig,
        v: Boolean,
    ) = nConfigGrease(config.handle, v)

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
    ): QuicheConn =
        QuicheConn(
            nConnect(
                serverNameAddr,
                serverNameLen,
                scidAddr,
                scidLen,
                localAddr,
                localAddrLen,
                peerAddr,
                peerAddrLen,
                config.handle,
            ),
        )

    override fun connFree(conn: QuicheConn) = nConnFree(conn.handle)

    override fun connRecv(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
        recvInfo: QuicheRecvInfo,
    ): Int = nConnRecv(conn.handle, buf, bufLen, recvInfo.handle)

    override fun connSend(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
        sendInfo: QuicheSendInfo,
    ): Int = nConnSend(conn.handle, buf, bufLen, sendInfo.handle)

    override fun connSendFrom(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
        fromAddr: Long,
        fromLen: Int,
        sendInfo: QuicheSendInfo,
    ): Int = nConnSendFrom(conn.handle, buf, bufLen, fromAddr, fromLen, sendInfo.handle)

    override fun connStreamRecv(
        conn: QuicheConn,
        streamId: QuicStreamId,
        buf: Long,
        bufLen: Int,
    ): StreamRecvResult {
        // quiche's out_error_code lands in this thread's scratch; see [errorCodeScratch].
        val scratch = errorCodeScratch.get()
        val raw = nConnStreamRecv(conn.handle, streamId.id, buf, bufLen, scratch.nativeMemoryAccess!!.nativeAddress.toLong())
        // JNI packs result: lower 63 bits = bytes read, bit 63 = FIN flag.
        // Negative values are quiche error codes (small negative, so lower 63 bits are huge).
        val lower63 = raw and 0x7FFFFFFFFFFFFFFFL
        if (lower63 <= bufLen.toLong()) {
            val bytesRead = lower63.toInt()
            val fin = raw and (1L shl 63) != 0L
            return StreamRecvResult.Data(bytesRead, fin)
        }
        return when (raw) {
            QUICHE_ERR_DONE -> StreamRecvResult.Done
            // The C shim wrote the 8 bytes straight to native memory (it only has the raw address, not the
            // buffer object); read them back big-endian by absolute index.
            QUICHE_ERR_STREAM_RESET.toLong() -> StreamRecvResult.Reset(QuicAppErrorCode(scratch.readErrorCode()))
            else -> StreamRecvResult.Error(raw.toInt())
        }
    }

    override fun connStreamRecvStep(
        conn: QuicheConn,
        streamId: QuicStreamId,
        buf: Long,
        bufLen: Int,
    ): StreamRecvStep {
        val scratch = errorCodeScratch.get()
        val raw = nConnStreamRecv(conn.handle, streamId.id, buf, bufLen, scratch.nativeMemoryAccess!!.nativeAddress.toLong())
        // The same packing as [connStreamRecv]: lower 63 bits = bytes read, bit 63 = FIN; an error code is huge in them.
        val lower63 = raw and 0x7FFFFFFFFFFFFFFFL
        if (lower63 <= bufLen.toLong()) return StreamRecvStep.data(lower63.toInt(), raw < 0)
        return when (raw) {
            QUICHE_ERR_DONE -> StreamRecvStep.error(StreamRecvStep.QUICHE_ERR_DONE_CODE)
            QUICHE_ERR_STREAM_RESET.toLong() -> StreamRecvStep.reset(QuicAppErrorCode(scratch.readErrorCode()))
            else -> StreamRecvStep.error(raw.toInt())
        }
    }

    override fun connStreamSend(
        conn: QuicheConn,
        streamId: QuicStreamId,
        buf: Long,
        bufLen: Int,
        fin: Boolean,
    ): StreamSendResult {
        // quiche's out_error_code lands in this thread's scratch; see [errorCodeScratch]. quiche fills the
        // code big-endian only on STREAM_STOPPED / STREAM_RESET (it leaves it untouched otherwise).
        val scratch = errorCodeScratch.get()
        val result = nConnStreamSend(conn.handle, streamId.id, buf, bufLen, fin, scratch.nativeMemoryAccess!!.nativeAddress.toLong())
        val code =
            if (result == QUICHE_ERR_STREAM_STOPPED || result == QUICHE_ERR_STREAM_RESET) {
                // The C shim wrote the 8 bytes straight to native memory; it only has the raw address, not
                // the buffer object, so it can't (and shouldn't) touch the JVM-side read/write cursor.
                QuicAppErrorCode(scratch.readErrorCode())
            } else {
                null
            }
        return StreamSendResult(result, code)
    }

    override fun connStreamSendStep(
        conn: QuicheConn,
        streamId: QuicStreamId,
        buf: Long,
        bufLen: Int,
        fin: Boolean,
    ): StreamSendStep {
        val scratch = errorCodeScratch.get()
        val result = nConnStreamSend(conn.handle, streamId.id, buf, bufLen, fin, scratch.nativeMemoryAccess!!.nativeAddress.toLong())
        return StreamSendStep.of(result) { QuicAppErrorCode(scratch.readErrorCode()) }
    }

    /** The 8 bytes the C shim wrote big-endian, read by absolute index: no position bookkeeping. */
    private fun PlatformBuffer.readErrorCode(): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (this[i].toLong() and 0xFF)
        return v
    }

    /**
     * The 8-byte native out-parameter [connStreamRecv] and [connStreamSend] hand the C shim for quiche's
     * `out_error_code`: a buffer address (a FastNative-safe primitive), not a Java array.
     *
     * One per thread, allocated once. JniQuicheApi is a singleton every connection's driver loop calls,
     * so a single shared scratch would race; but a call and its read-back run on one thread with nothing
     * in between that can suspend, so a thread's own scratch cannot be overwritten by another call
     * before it is read. The FFM backend keeps its stream-iterator out-parameter the same way.
     *
     * It used to be allocated per call from `BufferFactory.deterministic()`, which on buffer's JDK 21+
     * tier is an `Arena.ofShared()` per call, and closing a shared arena makes the JVM handshake every
     * thread. That roughly doubled a JNI round trip on JDK 21 (p50 255 µs against 121 µs on buffer's
     * base tier) and put its p99 above a millisecond. [BufferFactory.Default] is GC-owned native memory
     * on every JVM and Android tier; the thread local's strong reference keeps it mapped for the life of
     * the thread, so no fence is needed around the native call.
     *
     * An anonymous subclass rather than `ThreadLocal.withInitial`, which needs Android API 26 (minSdk is 24).
     */
    private val errorCodeScratch: ThreadLocal<PlatformBuffer> =
        object : ThreadLocal<PlatformBuffer>() {
            override fun initialValue(): PlatformBuffer =
                BufferFactory.Default.allocate(8.bytes).also {
                    checkNotNull(it.nativeMemoryAccess) { "BufferFactory.Default gave a buffer without native memory" }
                }
        }

    override fun connStreamShutdown(
        conn: QuicheConn,
        streamId: QuicStreamId,
        direction: Int,
        err: Long,
    ): Int = nConnStreamShutdown(conn.handle, streamId.id, direction, err)

    override fun connStreamPriority(
        conn: QuicheConn,
        streamId: QuicStreamId,
        urgency: Int,
        incremental: Boolean,
    ): Int = nConnStreamPriority(conn.handle, streamId.id, urgency, incremental)

    override fun connStreamCapacity(
        conn: QuicheConn,
        streamId: QuicStreamId,
    ): Long = nConnStreamCapacity(conn.handle, streamId.id)

    override fun connPeerStreamsLeftBidi(conn: QuicheConn): Long = nConnPeerStreamsLeftBidi(conn.handle)

    override fun connPeerStreamsLeftUni(conn: QuicheConn): Long = nConnPeerStreamsLeftUni(conn.handle)

    override fun connPeerCert(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int = nConnPeerCert(conn.handle, buf, bufLen)

    override fun connPeerRefusal(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int = nConnPeerRefusal(conn.handle, buf, bufLen)

    override fun connPeerCertChainAt(
        conn: QuicheConn,
        index: Int,
        buf: Long,
        bufLen: Int,
    ): Int = nConnPeerCertChainAt(conn.handle, index, buf, bufLen)

    override fun connApplicationProto(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int = nConnApplicationProto(conn.handle, buf, bufLen)

    override fun connTraceId(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int = nConnTraceId(conn.handle, buf, bufLen)

    override fun connSourceId(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int = nConnSourceId(conn.handle, buf, bufLen)

    // --- Unreliable datagrams (RFC 9221) ---

    override fun configEnableDgram(
        config: QuicheConfig,
        enabled: Boolean,
        recvQueueLen: Long,
        sendQueueLen: Long,
    ) = nConfigEnableDgram(config.handle, enabled, recvQueueLen, sendQueueLen)

    override fun connDgramSend(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int = nConnDgramSend(conn.handle, buf, bufLen)

    override fun connDgramRecv(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): StreamRecvResult {
        // ssize_t: >= 0 length (datagrams have no FIN), QUICHE_ERR_DONE when none queued, else error.
        val raw = nConnDgramRecv(conn.handle, buf, bufLen)
        return when {
            raw >= 0 -> StreamRecvResult.Data(raw.toInt(), false)
            raw == QUICHE_ERR_DONE -> StreamRecvResult.Done
            else -> StreamRecvResult.Error(raw.toInt())
        }
    }

    override fun connDgramRecvStep(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): StreamRecvStep {
        val raw = nConnDgramRecv(conn.handle, buf, bufLen)
        return if (raw >= 0) StreamRecvStep.data(raw.toInt(), false) else StreamRecvStep.error(raw.toInt())
    }

    override fun connDgramMaxWritableBytes(conn: QuicheConn): Int {
        val raw = nConnDgramMaxWritableLen(conn.handle)
        return if (raw < 0) NO_DATAGRAM_ROOM else raw.toInt()
    }

    override fun connDgramPurgeOutgoing(conn: QuicheConn): Int = nConnDgramPurgeOutgoing(conn.handle).toInt()

    override fun connDgramSendQueueLen(conn: QuicheConn): Int = nConnDgramSendQueueLen(conn.handle).toInt()

    override fun connDgramRecvQueueLen(conn: QuicheConn): Int = nConnDgramRecvQueueLen(conn.handle).toInt()

    override fun hasReadableDgram(conn: QuicheConn): Boolean = nConnDgramRecvFrontLen(conn.handle) >= 0

    override fun connIsEstablished(conn: QuicheConn): Boolean = nConnIsEstablished(conn.handle)

    override fun connIsHandshakeConfirmed(conn: QuicheConn): Boolean = nConnIsHandshakeConfirmed(conn.handle)

    override fun connInitiateKeyUpdate(conn: QuicheConn): Boolean = nConnInitiateKeyUpdate(conn.handle)

    override fun connKeyUpdates(conn: QuicheConn): Long = nConnKeyUpdates(conn.handle)

    override fun connIsClosed(conn: QuicheConn): Boolean = nConnIsClosed(conn.handle)

    override fun connIsDraining(conn: QuicheConn): Boolean = nConnIsDraining(conn.handle)

    override fun connIsTimedOut(conn: QuicheConn): Boolean = nConnIsTimedOut(conn.handle)

    override fun connSetSession(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int = nConnSetSession(conn.handle, buf, bufLen)

    override fun connSession(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int = nConnSession(conn.handle, buf, bufLen)

    override fun connSetToken(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int = nConnSetToken(conn.handle, buf, bufLen)

    override fun connTakeNewToken(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int = nConnTakeNewToken(conn.handle, buf, bufLen)

    override fun connSendNewToken(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int = nConnSendNewToken(conn.handle, buf, bufLen)

    override fun connSetPeerAddressValidated(conn: QuicheConn): Int = nConnSetPeerAddressValidated(conn.handle)

    override fun connIsResumed(conn: QuicheConn): Boolean = nConnIsResumed(conn.handle)

    override fun connIsInEarlyData(conn: QuicheConn): Boolean = nConnIsInEarlyData(conn.handle)

    override fun connEarlyDataReason(conn: QuicheConn): Int = nConnEarlyDataReason(conn.handle)

    override fun connResetStreamsOnEarlyDataReject(conn: QuicheConn) = nConnResetStreamsOnEarlyDataReject(conn.handle)

    override fun connStreamDataUnacknowledged(conn: QuicheConn): Boolean = nConnStreamDataUnacknowledged(conn.handle)

    override fun connStreamSendCount(
        conn: QuicheConn,
        stream: Long,
        which: Int,
    ): Long = nConnStreamSendCount(conn.handle, stream, which)

    override fun connRecvGaps(conn: QuicheConn): Long = nConnRecvGaps(conn.handle)

    override fun connSkippedNumbers(conn: QuicheConn): Long = nConnSkippedNumbers(conn.handle)

    override fun connRecvRoom(conn: QuicheConn): Long = nConnRecvRoom(conn.handle)

    override fun connPeerError(conn: QuicheConn): QuicError? = readConnError(conn, peer = true)

    override fun connLocalError(conn: QuicheConn): QuicError? = readConnError(conn, peer = false)

    override fun connPeerClose(
        conn: QuicheConn,
        reasonOut: Long,
        reasonCapacity: Int,
    ): QuichePeerClose {
        // 5-slot layout contract with quiche_jni.c nConnPeerClose: is_app, code, named, frame type, reason length.
        val out = LongArray(5)
        if (!nConnPeerClose(conn.handle, reasonOut, reasonCapacity, out)) return QuichePeerClose.NotClosed
        if (out[0] != 0L) return QuichePeerClose.Application(QuicAppErrorCode(out[1]), out[4].toInt())
        val frame = if (out[2] != 0L) QuicCloseFrameType.Named(out[3]) else QuicCloseFrameType.NotNamed
        return QuichePeerClose.Transport(QuicError.fromTransportCode(out[1]), frame, out[4].toInt())
    }

    private fun readConnError(
        conn: QuicheConn,
        peer: Boolean,
    ): QuicError? {
        val out = longArrayOf(0L, 0L)
        if (!nConnError(conn.handle, peer, out)) return null
        val code = out[1]
        return if (out[0] != 0L) QuicError.ApplicationError(code) else QuicError.fromTransportCode(code)
    }

    override fun connStats(conn: QuicheConn): QuicConnStats? {
        // 13-slot layout contract with quiche_jni.c nConnStats — see the shim comment there.
        val out = LongArray(13)
        nConnStats(conn.handle, out)
        return QuicConnStats(
            recv = out[0],
            sent = out[1],
            lost = out[2],
            spuriousLost = out[3],
            retrans = out[4],
            sentBytes = out[5],
            recvBytes = out[6],
            ackedBytes = out[7],
            lostBytes = out[8],
            streamRetransBytes = out[9],
            dgramRecv = out[10],
            dgramSent = out[11],
            pathsCount = out[12],
        )
    }

    /** [connLossEvidence]'s and [connAckedBytes]'s out-array, one per thread: refilled by every call and read back before anything else runs. */
    private val connStatsScratch: ThreadLocal<LongArray> =
        object : ThreadLocal<LongArray>() {
            override fun initialValue(): LongArray = LongArray(CONN_STATS_SLOTS)
        }

    override fun connLossEvidence(conn: QuicheConn): Long {
        val out = connStatsScratch.get()
        nConnStats(conn.handle, out)
        return out[CONN_STATS_LOST_SLOT] + out[CONN_STATS_RETRANS_SLOT]
    }

    override fun connAckedBytes(conn: QuicheConn): Long {
        val out = connStatsScratch.get()
        nConnStats(conn.handle, out)
        return out[CONN_STATS_ACKED_BYTES_SLOT]
    }

    /**
     * [connPathStats]'s out-array, one per thread. An anonymous subclass rather than
     * `ThreadLocal.withInitial`, which needs Android API 26 (minSdk is 24). The shim writes all of them on
     * success and the result is read only on success, so a stale value from an earlier call is never read.
     */
    private val pathStatsScratch: ThreadLocal<LongArray> =
        object : ThreadLocal<LongArray>() {
            override fun initialValue(): LongArray = LongArray(PATH_STATS_SLOTS)
        }

    override fun connPathStats(
        conn: QuicheConn,
        pathIdx: Long,
    ): QuicPathStats? {
        // Layout contract with quiche_jni.c nConnPathStats — see the shim comment there. The
        // array is this thread's own, refilled by every call and read back before anything else can run
        // on the thread, so the per-flush path-validation poll allocates none.
        val out = pathStatsScratch.get()
        if (nConnPathStats(conn.handle, pathIdx, out) < 0) return null
        return QuicPathStats(
            local = keyAt(out, PATH_STATS_LOCAL_SLOT),
            remote = keyAt(out, PATH_STATS_PEER_SLOT),
            validationState = out[0],
            active = out[1] != 0L,
            recv = out[2],
            sent = out[3],
            lost = out[4],
            retrans = out[5],
            totalPtoCount = out[6],
            rtt = out[7].nanoseconds,
            minRtt = out[8].nanoseconds,
            maxRtt = out[9].nanoseconds,
            rttvar = out[10].nanoseconds,
            cwnd = out[11],
            sentBytes = out[12],
            recvBytes = out[13],
            lostBytes = out[14],
            streamRetransBytes = out[15],
            pmtu = out[16],
            deliveryRate = out[17],
        )
    }

    /**
     * Bound here rather than inherited, because there is no inheritable answer: the interface
     * declares [connPeerTransportParams] abstract precisely so no backend can quietly report
     * "unknown" for a value that silently switches active migration off.
     */
    override fun connPeerTransportParams(conn: QuicheConn): PeerTransportParams {
        // 13-slot layout contract with quiche_jni.c nConnPeerTransportParams — see the shim comment there.
        val out = LongArray(13)
        if (!nConnPeerTransportParams(conn.handle, out)) return PeerTransportParams.NotYetNegotiated
        return PeerTransportParams.Negotiated(
            maxIdleTimeoutMillis = out[0],
            maxUdpPayloadSize = out[1],
            initialMaxData = out[2],
            initialMaxStreamDataBidiLocal = out[3],
            initialMaxStreamDataBidiRemote = out[4],
            initialMaxStreamDataUni = out[5],
            initialMaxStreamsBidi = out[6],
            initialMaxStreamsUni = out[7],
            ackDelayExponent = out[8],
            maxAckDelayMillis = out[9],
            disableActiveMigration = out[10] != 0L,
            activeConnIdLimit = out[11],
            maxDatagramFrameSize = out[12],
        )
    }

    override fun connTimeout(conn: QuicheConn): Duration? {
        val nanos = nConnTimeoutAsNanos(conn.handle)
        // JNI casts uint64_t to jlong: UINT64_MAX becomes -1L (or any negative)
        return if (nanos < 0) null else nanos.nanoseconds
    }

    override fun connTimeoutNanos(conn: QuicheConn): Long {
        val nanos = nConnTimeoutAsNanos(conn.handle)
        return if (nanos < 0) NO_TIMEOUT_NANOS else nanos
    }

    override fun connOnTimeout(conn: QuicheConn) = nConnOnTimeout(conn.handle)

    /** This backend's virtual clock: a simulation pins libquiche to its own instant. */
    internal val virtualClock: QuicheVirtualClock =
        object : QuicheVirtualClock {
            override fun setThreadVirtualTimeNanos(nanos: Long) = nSetVirtualTimeNanos(nanos)

            override fun clearThreadVirtualTime() = nClearVirtualTime()
        }

    /** This backend's clock pin: a loop pins libquiche to the instant it read for its pass. */
    internal val clockPin: QuicheClockPin =
        object : QuicheClockPin {
            override fun pinMonotonic(nanos: Long): PinAnswer =
                if (nPinMonotonicTimeNanos(nanos) == PINNED) PinAnswer.Pinned else PinAnswer.Unsupported

            override fun unpin() = nClearVirtualTime()
        }

    init {
        QuicheClockPins.bind(this, clockPin)
        QuicheVirtualClocks.loaded(virtualClock)
    }

    override fun connSendAckEliciting(conn: QuicheConn): Int = nConnSendAckEliciting(conn.handle).toInt()

    override fun connProbeNow(conn: QuicheConn): Int = nConnProbeNow(conn.handle).toInt()

    override fun connPathAnswers(
        conn: QuicheConn,
        which: Int,
    ): Long = nConnPathAnswers(conn.handle, which)

    override fun connRequeuePath(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): Int = nConnRequeuePath(conn.handle, localAddr, localLen, peerAddr, peerLen).toInt()

    override fun connPathState(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): Int = nConnPathState(conn.handle, localAddr, localLen, peerAddr, peerLen)

    override fun connRetirePathDcid(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): Int = nConnRetirePathDcid(conn.handle, localAddr, localLen, peerAddr, peerLen)

    override fun configSetInitialRtt(
        config: QuicheConfig,
        nanos: Long,
    ) = nConfigSetInitialRtt(config.handle, nanos)

    override fun connSetHandshakePtoCeiling(
        conn: QuicheConn,
        ceiling: PtoCeiling,
    ) = nConnSetHandshakePtoCeiling(conn.handle, ptoCeilingFirstNanos(ceiling), ptoCeilingGrowth(ceiling), ptoCeilingMaxNanos(ceiling))

    override fun connHandshakePtoCeilingHeld(conn: QuicheConn): Boolean = nConnHandshakePtoCeilingHeld(conn.handle)

    override fun connClose(
        conn: QuicheConn,
        error: QuicError,
        reasonAddr: Long,
        reasonLen: Int,
    ): Int = nConnClose(conn.handle, error is QuicError.ApplicationError, error.closeCode(), reasonAddr, reasonLen)

    override fun connSetQlogPath(
        conn: QuicheConn,
        path: String,
        title: String,
        desc: String,
    ): Boolean = nConnSetQlogPath(conn.handle, path, title, desc)

    override fun connQlogBytes(conn: QuicheConn): Long = nConnQlogBytes(conn.handle)

    override fun connQlogWriteThrough(conn: QuicheConn) = nConnQlogWriteThrough(conn.handle)

    override fun qlogSync(): Boolean = nQlogSync()

    override fun configLogKeys(config: QuicheConfig) = nConfigLogKeys(config.handle)

    override fun connSetKeylogPath(
        conn: QuicheConn,
        path: String,
    ): Boolean = nConnSetKeylogPath(conn.handle, path)

    // --- Multipath ---
    override fun configOfferMultipath(
        config: QuicheConfig,
        largest: MultipathId,
    ): Int = nConfigOfferMultipath(config.handle, largest.value)

    override fun connMaxPathId(conn: QuicheConn): PathIdLimit = PathIdLimit(nConnMaxPathId(conn.handle))

    override fun connScidsLeftOnPath(
        conn: QuicheConn,
        path: MultipathId,
    ): Long = nConnScidsLeftOnPath(conn.handle, path.value)

    override fun connNewScidOnPath(
        conn: QuicheConn,
        path: MultipathId,
        scidAddr: Long,
        scidLen: Int,
        resetTokenAddr: Long,
    ): QuicheNumber = QuicheNumber(nConnNewScidOnPath(conn.handle, path.value, scidAddr, scidLen, resetTokenAddr))

    override fun connOpenPath(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
        initialRttNanos: Long,
    ): PathOpening = PathOpening(nConnOpenPath(conn.handle, localAddr, localLen, peerAddr, peerLen, initialRttNanos))

    override fun connCarryOnPath(
        conn: QuicheConn,
        order: CarryOrder,
    ): Int = nConnCarryOnPath(conn.handle, order.raw)

    override fun connAbandonPath(
        conn: QuicheConn,
        path: MultipathId,
        errorCode: Long,
    ): Int = nConnAbandonPath(conn.handle, path.value, errorCode)

    override fun connSetPathWish(
        conn: QuicheConn,
        path: MultipathId,
        wish: PathWish,
    ): Int = nConnSetPathWish(conn.handle, path.value, wish == PathWish.Backup)

    override fun connAnswerWhereAsked(conn: QuicheConn): Int = nConnAnswerWhereAsked(conn.handle)

    override fun connPaths(
        conn: QuicheConn,
        out: Long,
        maxPaths: Int,
    ): Int = nConnPaths(conn.handle, out, maxPaths)

    // --- Path migration ---
    override fun connProbePath(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): ProbeOutcome {
        // Same packing as nConnMigrate: >= 0 is the DCID sequence number quiche linked to the probed
        // path, < 0 is a quiche error code. Real DCID sequence numbers are tiny, so this is
        // unambiguous in practice.
        val raw = nConnProbePath(conn.handle, localAddr, localLen, peerAddr, peerLen)
        return if (raw >= 0) ProbeOutcome.Probed(raw) else ProbeOutcome.Rejected(raw.toInt())
    }

    override fun connProbePathWith(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
        initialRttNanos: Long,
    ): ProbeOutcome {
        val raw = nConnProbePathWith(conn.handle, localAddr, localLen, peerAddr, peerLen, initialRttNanos)
        return if (raw >= 0) ProbeOutcome.Probed(raw) else ProbeOutcome.Rejected(raw.toInt())
    }

    override fun connNewScid(
        conn: QuicheConn,
        scidAddr: Long,
        scidLen: Int,
        resetTokenAddr: Long,
        retireIfNeeded: Boolean,
        seqOut: Long,
    ): Int = nConnNewScid(conn.handle, scidAddr, scidLen, resetTokenAddr, retireIfNeeded, seqOut)

    override fun connMigrate(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): MigrateOutcome {
        // JNI packs the result: >= 0 is the migrated path's DCID sequence number, < 0 is a quiche
        // error code. Real DCID sequence numbers are tiny, so this is unambiguous in practice.
        val raw = nConnMigrate(conn.handle, localAddr, localLen, peerAddr, peerLen)
        return if (raw >= 0) MigrateOutcome.Migrated(raw) else MigrateOutcome.Rejected(raw.toInt())
    }

    override fun connRetireDcid(
        conn: QuicheConn,
        dcidSeq: Long,
    ): Int = nConnRetireDcid(conn.handle, dcidSeq)

    override fun connMigrateSource(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        seqOut: Long,
    ): Int = nConnMigrateSource(conn.handle, localAddr, localLen, seqOut)

    override fun connAvailableDcids(conn: QuicheConn): Long = nConnAvailableDcids(conn.handle)

    override fun connScidsLeft(conn: QuicheConn): Long = nConnScidsLeft(conn.handle)

    override fun connRetiredScids(conn: QuicheConn): Int = nConnRetiredScids(conn.handle)

    override fun connDrainRetiredScids(
        conn: QuicheConn,
        out: Long,
        maxIds: Int,
    ): Int = nConnDrainRetiredScids(conn.handle, out, maxIds)

    override fun connActiveScids(conn: QuicheConn): Int = nConnActiveScids(conn.handle)

    override fun connOwnIds(conn: QuicheConn): OwnIdFacts = OwnIdFacts(nConnOwnIds(conn.handle))

    override fun connReadSourceIds(
        conn: QuicheConn,
        out: Long,
        maxIds: Int,
    ): Int = nConnReadSourceIds(conn.handle, out, maxIds)

    override fun connPathEventNext(
        conn: QuicheConn,
        localOut: Long,
        localLenOut: Long,
        peerOut: Long,
        peerLenOut: Long,
    ): QuichePathEventType? {
        val raw = nConnPathEventNext(conn.handle, localOut, localLenOut, peerOut, peerLenOut)
        return if (raw < 0) null else QuichePathEventType.entries[raw]
    }

    // --- Server-side ---
    override fun configLoadCertChainFromPemFile(
        config: QuicheConfig,
        pathAddr: Long,
    ): Int = nConfigLoadCertChainFromPemFile(config.handle, pathAddr)

    override fun configLoadPrivKeyFromPemFile(
        config: QuicheConfig,
        pathAddr: Long,
    ): Int = nConfigLoadPrivKeyFromPemFile(config.handle, pathAddr)

    override fun configUsePemIdentity(
        config: QuicheConfig,
        chainAddr: Long,
        chainLen: Int,
        keyAddr: Long,
        keyLen: Int,
    ): Int = nConfigUsePemIdentity(config.handle, chainAddr, chainLen, keyAddr, keyLen)

    override fun configUsePkcs12Identity(
        config: QuicheConfig,
        storeAddr: Long,
        storeLen: Int,
        passwordAddr: Long,
    ): Int = nConfigUsePkcs12Identity(config.handle, storeAddr, storeLen, passwordAddr)

    override fun configLoadVerifyLocationsFromFile(
        config: QuicheConfig,
        pathAddr: Long,
    ): Int = nConfigLoadVerifyLocationsFromFile(config.handle, pathAddr)

    override fun configLoadVerifyLocationsFromDirectory(
        config: QuicheConfig,
        pathAddr: Long,
    ): Int = nConfigLoadVerifyLocationsFromDirectory(config.handle, pathAddr)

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
    ): Int =
        nHeaderInfo(
            buf,
            bufLen,
            dcil,
            versionOut,
            typeOut,
            scidOut,
            scidLenOut,
            dcidOut,
            dcidLenOut,
            tokenOut,
            tokenLenOut,
        )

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
    ): QuicheAccept =
        QuicheAccept.of(
            nAccept(
                scidAddr,
                scidLen,
                odcidAddr,
                odcidLen,
                localAddr,
                localAddrLen,
                peerAddr,
                peerAddrLen,
                config.handle,
            ),
        )

    override fun negotiateVersion(
        scidAddr: Long,
        scidLen: Int,
        dcidAddr: Long,
        dcidLen: Int,
        outAddr: Long,
        outLen: Int,
    ): Int = nNegotiateVersion(scidAddr, scidLen, dcidAddr, dcidLen, outAddr, outLen)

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
    ): Int = nRetry(scidAddr, scidLen, dcidAddr, dcidLen, newScidAddr, newScidLen, tokenAddr, tokenLen, version, outAddr, outLen)

    override fun refuse(
        scidAddr: Long,
        scidLen: Int,
        dcidAddr: Long,
        dcidLen: Int,
        version: Int,
        errorCode: Long,
        outAddr: Long,
        outLen: Int,
    ): Int = nRefuse(scidAddr, scidLen, dcidAddr, dcidLen, version, errorCode, outAddr, outLen)

    // --- Stream iteration ---
    override fun connReadable(conn: QuicheConn): QuicheStreamIter = QuicheStreamIter(nConnReadable(conn.handle))

    override fun connWritable(conn: QuicheConn): QuicheStreamIter = QuicheStreamIter(nConnWritable(conn.handle))

    override fun connStreamWritableNext(conn: QuicheConn): Long = nConnStreamWritableNext(conn.handle)

    override fun streamIterNext(iter: QuicheStreamIter): QuicStreamId? {
        if (iter.isExhausted) return null
        val raw = nStreamIterNext(iter.handle)
        return if (raw >= 0) QuicStreamId(raw) else null
    }

    override fun streamIterNextId(iter: QuicheStreamIter): NextStream {
        if (iter.isExhausted) return NextStream.End
        val raw = nStreamIterNext(iter.handle)
        return if (raw >= 0) NextStream.of(QuicStreamId(raw)) else NextStream.End
    }

    override fun streamIterFree(iter: QuicheStreamIter) {
        if (!iter.isExhausted) nStreamIterFree(iter.handle)
    }

    // --- Helpers ---
    override fun recvInfoNew(
        fromAddr: Long,
        fromAddrLen: Int,
        toAddr: Long,
        toAddrLen: Int,
    ): QuicheRecvInfo = QuicheRecvInfo(allocatedOrOutOfMemory(nRecvInfoNew(fromAddr, fromAddrLen, toAddr, toAddrLen), "quiche_recv_info"))

    override fun recvInfoFree(info: QuicheRecvInfo) = nRecvInfoFree(info.handle)

    override fun sendInfoNew(): QuicheSendInfo = QuicheSendInfo(allocatedOrOutOfMemory(nSendInfoNew(), "quiche_send_info"))

    override fun sendInfoFree(info: QuicheSendInfo) = nSendInfoFree(info.handle)

    override fun sendInfoToAddr(info: QuicheSendInfo): Long = nSendInfoToAddr(info.handle)

    override fun sendInfoToAddrLen(info: QuicheSendInfo): Int = nSendInfoToAddrLen(info.handle)

    override fun sendInfoFromAddr(info: QuicheSendInfo): Long = nSendInfoFromAddr(info.handle)

    override fun sendInfoFromAddrLen(info: QuicheSendInfo): Int = nSendInfoFromAddrLen(info.handle)

    override fun sendInfoAtNanos(info: QuicheSendInfo): Long = nSendInfoAtNanos(info.handle)

    override fun sockAddrFamily(addr: Long): Int = nSockAddrFamily(addr)

    override fun sockAddrPort(addr: Long): Int = nSockAddrPort(addr)

    override fun sockAddrV4(addr: Long): Long = nSockAddrV4(addr)

    override fun sockAddrV6Hi(addr: Long): Long = nSockAddrV6Hi(addr)

    override fun sockAddrV6Lo(addr: Long): Long = nSockAddrV6Lo(addr)

    override fun connActivePathRttNanos(conn: QuicheConn): Long {
        val out = pathStatsScratch.get()
        var index = 0L
        while (nConnPathStats(conn.handle, index++, out) >= 0) {
            if (out[PATH_STATS_ACTIVE_SLOT] != 0L) return out[PATH_STATS_RTT_SLOT]
        }
        return NO_RTT_NANOS
    }

    override fun connActivePathProbes(conn: QuicheConn): Long = nConnActivePathProbes(conn.handle)

    private const val QUICHE_ERR_DONE = -1L

    /** What `quiche_pin_monotonic_time_nanos` returns when it pinned. */
    private const val PINNED = 1
    private const val CONN_STATS_SLOTS = 13 // quiche_jni.c nConnStats slot count
    private const val CONN_STATS_LOST_SLOT = 2
    private const val CONN_STATS_RETRANS_SLOT = 4
    private const val CONN_STATS_ACKED_BYTES_SLOT = 7
    private const val PATH_STATS_SLOTS = 26 // quiche_jni.c nConnPathStats slot count
    private const val PATH_STATS_ACTIVE_SLOT = 1
    private const val PATH_STATS_LOCAL_SLOT = 18
    private const val PATH_STATS_PEER_SLOT = 22

    /** The address the shim's put_sockaddr wrote at [slot]. */
    private fun keyAt(
        out: LongArray,
        slot: Int,
    ): PeerKey =
        when (out[slot]) {
            4L -> PeerKey.v4(out[slot + 1].toInt(), out[slot + 3])
            6L -> PeerKey.v6(out[slot + 1].toInt(), out[slot + 2], out[slot + 3])
            else -> PeerKey.Unknown
        }

    private const val PATH_STATS_RTT_SLOT = 7

    // --- JNI externals (raw Long — JNI doesn't understand inline classes) ---
    @JvmStatic private external fun nConfigNew(version: Int): Long

    @JvmStatic private external fun nConfigFree(config: Long)

    @JvmStatic private external fun nConfigSetApplicationProtos(
        config: Long,
        protosAddr: Long,
        protosLen: Int,
    ): Int

    @JvmStatic private external fun nConfigSetMaxIdleTimeout(
        config: Long,
        timeout: Long,
    )

    @JvmStatic private external fun nConfigSetMaxRecvUdpPayloadSize(
        config: Long,
        size: Long,
    )

    @JvmStatic private external fun nConfigSetMaxSendUdpPayloadSize(
        config: Long,
        size: Long,
    )

    @JvmStatic private external fun nConfigSetInitialMaxData(
        config: Long,
        v: Long,
    )

    @JvmStatic private external fun nConfigSetActiveConnectionIdLimit(
        config: Long,
        v: Long,
    )

    @JvmStatic private external fun nConfigSetInitialMaxStreamDataBidiLocal(
        config: Long,
        v: Long,
    )

    @JvmStatic private external fun nConfigSetInitialMaxStreamDataBidiRemote(
        config: Long,
        v: Long,
    )

    @JvmStatic private external fun nConfigSetInitialMaxStreamDataUni(
        config: Long,
        v: Long,
    )

    @JvmStatic private external fun nConfigSetInitialMaxStreamsBidi(
        config: Long,
        v: Long,
    )

    @JvmStatic private external fun nConfigSetInitialMaxStreamsUni(
        config: Long,
        v: Long,
    )

    @JvmStatic private external fun nConfigSetDisableActiveMigration(
        config: Long,
        v: Boolean,
    )

    @JvmStatic private external fun nConfigTrustOwnRoots(
        config: Long,
        pemAddr: Long,
        pemLen: Int,
    ): Int

    @JvmStatic private external fun nConfigPinPeerKeys(
        config: Long,
        hashesAddr: Long,
        count: Int,
        ownCertificateAlone: Boolean,
    ): Boolean

    @JvmStatic private external fun nConfigSkipServerName(config: Long)

    @JvmStatic private external fun nConnPeerRefusal(
        conn: Long,
        buf: Long,
        bufLen: Int,
    ): Int

    @JvmStatic private external fun nConfigRequireClientCert(config: Long): Boolean

    @JvmStatic private external fun nConfigCollectClientChainUnjudged(
        config: Long,
        require: Boolean,
    ): Boolean

    @JvmStatic private external fun nConfigVerifyPeer(
        config: Long,
        v: Boolean,
    )

    @JvmStatic private external fun nConfigEnablePacing(
        config: Long,
        v: Boolean,
    )

    @JvmStatic private external fun nConfigSetMaxPacingRate(
        config: Long,
        v: Long,
    )

    @JvmStatic private external fun nConfigSetCcAlgorithm(
        config: Long,
        algo: Int,
    )

    @JvmStatic private external fun nConfigEnableHystart(
        config: Long,
        v: Boolean,
    )

    @JvmStatic private external fun nConfigSetInitialCongestionWindowPackets(
        config: Long,
        packets: Long,
    )

    @JvmStatic private external fun nConfigSetMaxConnectionWindow(
        config: Long,
        v: Long,
    )

    @JvmStatic private external fun nConfigSetMaxStreamWindow(
        config: Long,
        v: Long,
    )

    @JvmStatic private external fun nConfigDiscoverPmtu(
        config: Long,
        v: Boolean,
    )

    @JvmStatic private external fun nConfigEnableEarlyData(config: Long)

    @JvmStatic private external fun nConfigSetTicketKey(
        config: Long,
        keyAddr: Long,
        keyLen: Int,
    ): Int

    @JvmStatic private external fun nConfigSetStatelessResetToken(
        config: Long,
        tokenAddr: Long,
    )

    @JvmStatic private external fun nConfigGrease(
        config: Long,
        v: Boolean,
    )

    @JvmStatic private external fun nConnect(
        serverNameAddr: Long,
        serverNameLen: Int,
        scidAddr: Long,
        scidLen: Int,
        localAddr: Long,
        localAddrLen: Int,
        peerAddr: Long,
        peerAddrLen: Int,
        config: Long,
    ): Long

    @JvmStatic private external fun nConnFree(conn: Long)

    // Hot path — @FastNative for ~3x faster JNI transitions on Android 8+
    // (no-op on JVM, annotation resolved by ART at runtime)
    @FastNative
    @JvmStatic
    private external fun nConnRecv(
        conn: Long,
        buf: Long,
        bufLen: Int,
        recvInfo: Long,
    ): Int

    @FastNative
    @JvmStatic
    private external fun nConnSend(
        conn: Long,
        buf: Long,
        bufLen: Int,
        sendInfo: Long,
    ): Int

    @FastNative
    @JvmStatic
    private external fun nConnSendFrom(
        conn: Long,
        buf: Long,
        bufLen: Int,
        fromAddr: Long,
        fromLen: Int,
        sendInfo: Long,
    ): Int

    @FastNative
    @JvmStatic
    private external fun nConnStreamRecv(
        conn: Long,
        streamId: Long,
        buf: Long,
        bufLen: Int,
        errorOut: Long,
    ): Long

    @FastNative
    @JvmStatic
    private external fun nConnStreamSend(
        conn: Long,
        streamId: Long,
        buf: Long,
        bufLen: Int,
        fin: Boolean,
        errorOut: Long,
    ): Int

    @FastNative
    @JvmStatic
    private external fun nConnStreamCapacity(
        conn: Long,
        streamId: Long,
    ): Long

    @FastNative
    @JvmStatic
    private external fun nConnPeerStreamsLeftBidi(conn: Long): Long

    @FastNative
    @JvmStatic
    private external fun nConnPeerStreamsLeftUni(conn: Long): Long

    @FastNative
    @JvmStatic
    private external fun nConnStreamShutdown(
        conn: Long,
        streamId: Long,
        direction: Int,
        err: Long,
    ): Int

    @FastNative
    @JvmStatic
    private external fun nConnStreamPriority(
        conn: Long,
        streamId: Long,
        urgency: Int,
        incremental: Boolean,
    ): Int

    @FastNative
    @JvmStatic
    private external fun nConnPeerCert(
        conn: Long,
        buf: Long,
        bufLen: Int,
    ): Int

    @FastNative
    @JvmStatic
    private external fun nConnPeerCertChainAt(
        conn: Long,
        index: Int,
        buf: Long,
        bufLen: Int,
    ): Int

    @FastNative
    @JvmStatic
    private external fun nConnApplicationProto(
        conn: Long,
        buf: Long,
        bufLen: Int,
    ): Int

    @FastNative
    @JvmStatic
    private external fun nConnTraceId(
        conn: Long,
        buf: Long,
        bufLen: Int,
    ): Int

    @FastNative
    @JvmStatic
    private external fun nConnSourceId(
        conn: Long,
        buf: Long,
        bufLen: Int,
    ): Int

    // Not @FastNative: writes the result through a JNI array region (SetLongArrayRegion).
    @JvmStatic
    private external fun nConnError(
        conn: Long,
        peer: Boolean,
        out: LongArray,
    ): Boolean

    // Not @FastNative: writes the result through a JNI array region (SetLongArrayRegion).
    @JvmStatic
    private external fun nConnPeerClose(
        conn: Long,
        reasonOut: Long,
        reasonCapacity: Int,
        out: LongArray,
    ): Boolean

    // Not @FastNative: writes the result through a JNI array region (SetLongArrayRegion).
    @JvmStatic
    private external fun nConnStats(
        conn: Long,
        out: LongArray,
    )

    // Not @FastNative: writes the result through a JNI array region (SetLongArrayRegion).
    @JvmStatic
    private external fun nConnPathStats(
        conn: Long,
        pathIdx: Long,
        out: LongArray,
    ): Int

    // Not @FastNative: writes the result through a JNI array region (SetLongArrayRegion).
    @JvmStatic
    private external fun nConnPeerTransportParams(
        conn: Long,
        out: LongArray,
    ): Boolean

    @JvmStatic
    private external fun nConfigEnableDgram(
        config: Long,
        enabled: Boolean,
        recvQueueLen: Long,
        sendQueueLen: Long,
    )

    @FastNative
    @JvmStatic
    private external fun nConnDgramSend(
        conn: Long,
        buf: Long,
        bufLen: Int,
    ): Int

    @FastNative
    @JvmStatic
    private external fun nConnDgramRecv(
        conn: Long,
        buf: Long,
        bufLen: Int,
    ): Long

    @FastNative
    @JvmStatic
    private external fun nConnDgramRecvFrontLen(conn: Long): Long

    @FastNative
    @JvmStatic
    private external fun nConnDgramRecvQueueLen(conn: Long): Long

    @JvmStatic
    private external fun nConnDgramPurgeOutgoing(conn: Long): Long

    @FastNative
    @JvmStatic
    private external fun nConnDgramSendQueueLen(conn: Long): Long

    @FastNative
    @JvmStatic
    private external fun nConnDgramMaxWritableLen(conn: Long): Long

    @FastNative
    @JvmStatic
    private external fun nConnIsEstablished(conn: Long): Boolean

    @JvmStatic private external fun nConnIsClosed(conn: Long): Boolean

    @JvmStatic private external fun nConnIsDraining(conn: Long): Boolean

    @JvmStatic private external fun nConnIsTimedOut(conn: Long): Boolean

    @JvmStatic private external fun nConnSetSession(
        conn: Long,
        buf: Long,
        bufLen: Int,
    ): Int

    @JvmStatic private external fun nConnSession(
        conn: Long,
        buf: Long,
        bufLen: Int,
    ): Int

    @JvmStatic private external fun nConnSetToken(
        conn: Long,
        buf: Long,
        bufLen: Int,
    ): Int

    @JvmStatic private external fun nConnTakeNewToken(
        conn: Long,
        buf: Long,
        bufLen: Int,
    ): Int

    @JvmStatic private external fun nConnSendNewToken(
        conn: Long,
        buf: Long,
        bufLen: Int,
    ): Int

    @JvmStatic private external fun nConnSetPeerAddressValidated(conn: Long): Int

    @JvmStatic private external fun nConnIsResumed(conn: Long): Boolean

    @JvmStatic private external fun nConnIsInEarlyData(conn: Long): Boolean

    @JvmStatic private external fun nConnEarlyDataReason(conn: Long): Int

    @JvmStatic private external fun nConnResetStreamsOnEarlyDataReject(conn: Long)

    @JvmStatic private external fun nConnStreamDataUnacknowledged(conn: Long): Boolean

    @JvmStatic private external fun nConnStreamSendCount(
        conn: Long,
        stream: Long,
        which: Int,
    ): Long

    @JvmStatic private external fun nConnRecvGaps(conn: Long): Long

    @JvmStatic private external fun nConnSkippedNumbers(conn: Long): Long

    @JvmStatic private external fun nConnRecvRoom(conn: Long): Long

    @JvmStatic private external fun nConnIsHandshakeConfirmed(conn: Long): Boolean

    @JvmStatic private external fun nConnInitiateKeyUpdate(conn: Long): Boolean

    @JvmStatic private external fun nConnKeyUpdates(conn: Long): Long

    @JvmStatic private external fun nConnTimeoutAsNanos(conn: Long): Long

    @JvmStatic private external fun nConnOnTimeout(conn: Long)

    // Caller-clock (RFC §6.1): thread-local, no conn handle — pins the calling thread's virtual clock in
    // the patched libquiche. Simulation-only; production never invokes these.
    @JvmStatic private external fun nSetVirtualTimeNanos(nanos: Long)

    @JvmStatic private external fun nClearVirtualTime()

    @JvmStatic private external fun nPinMonotonicTimeNanos(nanos: Long): Int

    @JvmStatic private external fun nConnSendAckEliciting(conn: Long): Long

    @JvmStatic private external fun nConnProbeNow(conn: Long): Long

    @JvmStatic private external fun nConnActivePathProbes(conn: Long): Long

    @JvmStatic private external fun nConnPathAnswers(
        conn: Long,
        which: Int,
    ): Long

    @JvmStatic private external fun nConnRequeuePath(
        conn: Long,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): Long

    @JvmStatic private external fun nConnPathState(
        conn: Long,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): Int

    @JvmStatic private external fun nConnRetirePathDcid(
        conn: Long,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): Int

    @JvmStatic private external fun nConfigSetInitialRtt(
        config: Long,
        nanos: Long,
    )

    @JvmStatic private external fun nConnSetHandshakePtoCeiling(
        conn: Long,
        firstNanos: Long,
        growth: Int,
        maxNanos: Long,
    )

    @JvmStatic private external fun nConnHandshakePtoCeilingHeld(conn: Long): Boolean

    @JvmStatic private external fun nConnClose(
        conn: Long,
        app: Boolean,
        err: Long,
        reasonAddr: Long,
        reasonLen: Int,
    ): Int

    // Not @FastNative: GetStringUTFChars copies the strings and may interact with the JVM heap.
    // Diagnostics one-shot (env-gated), never on the hot path.
    @JvmStatic
    private external fun nConnSetQlogPath(
        conn: Long,
        path: String,
        title: String,
        desc: String,
    ): Boolean

    @JvmStatic private external fun nConfigLogKeys(config: Long)

    @JvmStatic private external fun nConnQlogBytes(conn: Long): Long

    @JvmStatic private external fun nConnQlogWriteThrough(conn: Long)

    @JvmStatic private external fun nQlogSync(): Boolean

    @JvmStatic private external fun nConnSetKeylogPath(
        conn: Long,
        path: String,
    ): Boolean

    // --- Multipath JNI externals ---
    @JvmStatic private external fun nConfigOfferMultipath(
        config: Long,
        largest: Int,
    ): Int

    @JvmStatic private external fun nConnMaxPathId(conn: Long): Long

    @JvmStatic private external fun nConnScidsLeftOnPath(
        conn: Long,
        path: Int,
    ): Long

    @JvmStatic private external fun nConnNewScidOnPath(
        conn: Long,
        path: Int,
        scidAddr: Long,
        scidLen: Int,
        resetTokenAddr: Long,
    ): Long

    @JvmStatic private external fun nConnOpenPath(
        conn: Long,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
        initialRttNanos: Long,
    ): Long

    @JvmStatic private external fun nConnCarryOnPath(
        conn: Long,
        path: Long,
    ): Int

    @JvmStatic private external fun nConnAbandonPath(
        conn: Long,
        path: Int,
        errorCode: Long,
    ): Int

    @JvmStatic private external fun nConnSetPathWish(
        conn: Long,
        path: Int,
        backup: Boolean,
    ): Int

    @JvmStatic private external fun nConnAnswerWhereAsked(conn: Long): Int

    @JvmStatic private external fun nConnPaths(
        conn: Long,
        out: Long,
        maxPaths: Int,
    ): Int

    // --- Path migration JNI externals ---
    @JvmStatic private external fun nConnProbePath(
        conn: Long,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): Long

    @JvmStatic private external fun nConnProbePathWith(
        conn: Long,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
        initialRttNanos: Long,
    ): Long

    @JvmStatic private external fun nConnNewScid(
        conn: Long,
        scidAddr: Long,
        scidLen: Int,
        resetTokenAddr: Long,
        retireIfNeeded: Boolean,
        seqOut: Long,
    ): Int

    // Packed jlong: >= 0 is the migrated path's DCID sequence number, < 0 is a quiche error code.
    @JvmStatic private external fun nConnMigrate(
        conn: Long,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): Long

    @JvmStatic private external fun nConnMigrateSource(
        conn: Long,
        localAddr: Long,
        localLen: Int,
        seqOut: Long,
    ): Int

    @JvmStatic private external fun nConnAvailableDcids(conn: Long): Long

    @JvmStatic private external fun nConnRetireDcid(
        conn: Long,
        dcidSeq: Long,
    ): Int

    @JvmStatic private external fun nConnScidsLeft(conn: Long): Long

    @JvmStatic private external fun nConnRetiredScids(conn: Long): Int

    @JvmStatic private external fun nConnDrainRetiredScids(
        conn: Long,
        out: Long,
        maxIds: Int,
    ): Int

    @JvmStatic private external fun nConnActiveScids(conn: Long): Int

    @JvmStatic private external fun nConnOwnIds(conn: Long): Long

    @JvmStatic private external fun nConnReadSourceIds(
        conn: Long,
        out: Long,
        maxIds: Int,
    ): Int

    @JvmStatic private external fun nConnPathEventNext(
        conn: Long,
        localOut: Long,
        localLenOut: Long,
        peerOut: Long,
        peerLenOut: Long,
    ): Int

    @JvmStatic private external fun nRecvInfoNew(
        fromAddr: Long,
        fromAddrLen: Int,
        toAddr: Long,
        toAddrLen: Int,
    ): Long

    @JvmStatic private external fun nRecvInfoFree(ptr: Long)

    @JvmStatic private external fun nSendInfoNew(): Long

    @JvmStatic private external fun nSendInfoFree(ptr: Long)

    @JvmStatic private external fun nSendInfoToAddr(ptr: Long): Long

    @JvmStatic private external fun nSendInfoToAddrLen(ptr: Long): Int

    @JvmStatic private external fun nSendInfoFromAddr(ptr: Long): Long

    @JvmStatic private external fun nSendInfoFromAddrLen(ptr: Long): Int

    @JvmStatic private external fun nSendInfoAtNanos(ptr: Long): Long

    @JvmStatic private external fun nSockAddrFamily(addr: Long): Int

    @JvmStatic private external fun nSockAddrPort(addr: Long): Int

    @JvmStatic private external fun nSockAddrV4(addr: Long): Long

    @JvmStatic private external fun nSockAddrV6Hi(addr: Long): Long

    @JvmStatic private external fun nSockAddrV6Lo(addr: Long): Long

    // --- Server-side JNI externals ---
    @JvmStatic private external fun nConfigLoadCertChainFromPemFile(
        config: Long,
        pathAddr: Long,
    ): Int

    @JvmStatic private external fun nConfigLoadPrivKeyFromPemFile(
        config: Long,
        pathAddr: Long,
    ): Int

    @JvmStatic private external fun nConfigUsePemIdentity(
        config: Long,
        chainAddr: Long,
        chainLen: Int,
        keyAddr: Long,
        keyLen: Int,
    ): Int

    @JvmStatic private external fun nConfigUsePkcs12Identity(
        config: Long,
        storeAddr: Long,
        storeLen: Int,
        passwordAddr: Long,
    ): Int

    @JvmStatic private external fun nConfigLoadVerifyLocationsFromFile(
        config: Long,
        pathAddr: Long,
    ): Int

    @JvmStatic private external fun nConfigLoadVerifyLocationsFromDirectory(
        config: Long,
        pathAddr: Long,
    ): Int

    @JvmStatic private external fun nHeaderInfo(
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
    ): Int

    @JvmStatic private external fun nAccept(
        scidAddr: Long,
        scidLen: Int,
        odcidAddr: Long,
        odcidLen: Int,
        localAddr: Long,
        localAddrLen: Int,
        peerAddr: Long,
        peerAddrLen: Int,
        config: Long,
    ): Long

    @JvmStatic private external fun nRefuse(
        scidAddr: Long,
        scidLen: Int,
        dcidAddr: Long,
        dcidLen: Int,
        version: Int,
        errorCode: Long,
        outAddr: Long,
        outLen: Int,
    ): Int

    @JvmStatic private external fun nNegotiateVersion(
        scidAddr: Long,
        scidLen: Int,
        dcidAddr: Long,
        dcidLen: Int,
        outAddr: Long,
        outLen: Int,
    ): Int

    @JvmStatic private external fun nRetry(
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
    ): Int

    @FastNative
    @JvmStatic
    private external fun nConnReadable(conn: Long): Long

    @JvmStatic private external fun nConnWritable(conn: Long): Long

    @FastNative
    @JvmStatic
    private external fun nConnStreamWritableNext(conn: Long): Long

    @FastNative
    @JvmStatic
    private external fun nStreamIterNext(iter: Long): Long

    @JvmStatic private external fun nStreamIterFree(iter: Long)
}

/**
 * The JNI `n*InfoNew` allocators return 0 when `calloc` fails, where the FFM backend throws
 * [OutOfMemoryError] (`FfmQuicheApi.callocOrThrow`). Without this, the 0 reached the handle's `init`
 * and surfaced as an `IllegalArgumentException("... handle must not be null")`: the same failure
 * under a different type per backend, and one a caller handling allocation failure would not catch.
 */
internal fun allocatedOrOutOfMemory(
    handle: Long,
    what: String,
): Long {
    if (handle == 0L) throw OutOfMemoryError("calloc for a $what struct returned NULL")
    return handle
}
