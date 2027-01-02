package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Confined
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.CarryOrder
import com.ditchoom.quic.quiche.MigrateOutcome
import com.ditchoom.quic.quiche.ProbeOutcome
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.QuicheSendInfo
import com.ditchoom.quic.quiche.StreamRecvStep
import com.ditchoom.quic.quiche.StreamSendStep
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.observe.CLAIM_ENDED
import com.ditchoom.quic.quiche.core.observe.DriverActions
import com.ditchoom.quic.quiche.core.observe.DriverCall
import com.ditchoom.quic.quiche.core.observe.MORE_PATHS
import com.ditchoom.quic.quiche.core.observe.RECORDING_EDITION
import com.ditchoom.quic.quiche.core.observe.SEVERAL_PATHS
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.decodePeerKey
import com.ditchoom.quic.quiche.trace.TraceCapture

/**
 * The quiche one traced connection's parts call: [api], with every call that changes the connection and that no other
 * record of its flight says recorded as a [DriverCall] ([connSend] and [connRecv] only say when the path or the room changes; the
 * datagrams, writes, timeouts, closes and ids are recorded where they are made). A connection whose trace is off is
 * composed around [api] itself, so nothing of this is on its way.
 */
@Confined
internal class RecordedCalls(
    private val api: QuicheApi,
    private val role: QuicRole,
    first: PeerKey,
    private val actions: DriverActions,
    private val clock: LoopClock,
) : QuicheApi by api {
    /** Of the changing end of each path: a client's own address, a server's peer's. */
    private val paths = PathNumbers(first)
    private var claim = Claim.Holds
    private val arrivals = HashMap<Long, Int>()
    private var arrivedOn = 0
    private var leavesOn = 0
    private var writeRoom = 0
    private var window = 0L
    private var skipped = 0L

    private fun numberOf(address: Long): Int =
        when (val path = paths.of(api.decodePeerKey(address))) {
            is PathNumber.Its -> path.value
            is PathNumber.Shared -> {
                endClaim(MORE_PATHS)
                PathNumbers.MOST
            }
        }

    /** From here on the recording does not hold everything the driver did, for [why]: it says so, once. */
    private fun endClaim(why: Long) {
        if (claim == Claim.Ended) return
        claim = Claim.Ended
        record(DriverCall.Edition, a = CLAIM_ENDED, b = why)
    }

    /** The first thing a client does once both ends hold several paths: from then on acknowledgements name a path, which no replay knows. */
    override fun connCarryOnPath(
        conn: QuicheConn,
        order: CarryOrder,
    ): Int {
        endClaim(SEVERAL_PATHS)
        return api.connCarryOnPath(conn, order)
    }

    /** The first thing a server does then. */
    override fun connAnswerWhereAsked(conn: QuicheConn): Int {
        endClaim(SEVERAL_PATHS)
        return api.connAnswerWhereAsked(conn)
    }

    private fun changingEnd(
        local: Long,
        peer: Long,
    ): Int =
        numberOf(
            when (role) {
                QuicRole.Client -> local
                QuicRole.Server -> peer
            },
        )

    private fun record(
        call: DriverCall,
        path: Int = 0,
        a: Long = 0L,
        b: Long = 0L,
    ) = actions.call(call, clock.now().value, path, a, b)

    override fun recvInfoNew(
        fromAddr: Long,
        fromAddrLen: Int,
        toAddr: Long,
        toAddrLen: Int,
    ): QuicheRecvInfo =
        api.recvInfoNew(fromAddr, fromAddrLen, toAddr, toAddrLen).also { arrivals[it.handle] = changingEnd(toAddr, fromAddr) }

    override fun recvInfoFree(info: QuicheRecvInfo) {
        arrivals.remove(info.handle)
        api.recvInfoFree(info)
    }

    override fun connRecv(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
        recvInfo: QuicheRecvInfo,
    ): Int {
        val path = arrivals[recvInfo.handle] ?: 0
        if (path != arrivedOn) record(DriverCall.ArrivedOn, path)
        arrivedOn = path
        return api.connRecv(conn, buf, bufLen, recvInfo)
    }

    override fun connSend(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
        sendInfo: QuicheSendInfo,
    ): Int = written(conn, bufLen, sendInfo, api.connSend(conn, buf, bufLen, sendInfo))

    /** A replay asks quiche for anything and gets the same: what a path that does not carry owes is its proof, which quiche writes first. */
    override fun connSendFrom(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
        fromAddr: Long,
        fromLen: Int,
        sendInfo: QuicheSendInfo,
    ): Int = written(conn, bufLen, sendInfo, api.connSendFrom(conn, buf, bufLen, fromAddr, fromLen, sendInfo))

    private fun written(
        conn: QuicheConn,
        bufLen: Int,
        sendInfo: QuicheSendInfo,
        written: Int,
    ): Int {
        val skippedNow = api.connSkippedNumbers(conn)
        if (skippedNow != skipped) record(DriverCall.NumberSkipped, a = skippedNow - skipped)
        skipped = skippedNow
        if (written <= 0) return written
        val ahead = DepartsAt(api.sendInfoAtNanos(sendInfo)).after(clock.now())
        if (ahead > 0L) record(DriverCall.Departs, a = ahead)
        if (bufLen != writeRoom) record(DriverCall.WriteRoom, a = bufLen.toLong())
        writeRoom = bufLen
        val path = changingEnd(api.sendInfoFromAddr(sendInfo), api.sendInfoToAddr(sendInfo))
        if (path != leavesOn) record(DriverCall.LeavesOn, path)
        leavesOn = path
        return written
    }

    override fun connSendAckEliciting(conn: QuicheConn): Int =
        api.connSendAckEliciting(conn).also { record(DriverCall.Ping, a = it.toLong()) }

    override fun connProbeNow(conn: QuicheConn): Int = api.connProbeNow(conn).also { record(DriverCall.ProbeNow, a = it.toLong()) }

    override fun connProbePathWith(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
        initialRttNanos: Long,
    ): ProbeOutcome =
        api.connProbePathWith(conn, localAddr, localLen, peerAddr, peerLen, initialRttNanos).also {
            record(
                DriverCall.PathProbed,
                changingEnd(localAddr, peerAddr),
                initialRttNanos,
                when (it) {
                    is ProbeOutcome.Probed -> 1L
                    is ProbeOutcome.Rejected -> 0L
                },
            )
        }

    override fun connMigrate(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): MigrateOutcome =
        api.connMigrate(conn, localAddr, localLen, peerAddr, peerLen).also {
            record(
                DriverCall.PathMigrated,
                changingEnd(localAddr, peerAddr),
                when (it) {
                    is MigrateOutcome.Migrated -> 1L
                    is MigrateOutcome.Rejected -> 0L
                },
            )
        }

    override fun connRequeuePath(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): Int =
        api.connRequeuePath(conn, localAddr, localLen, peerAddr, peerLen).also {
            record(DriverCall.PathRequeued, changingEnd(localAddr, peerAddr), it.toLong())
        }

    override fun connRetirePathDcid(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): Int =
        api.connRetirePathDcid(conn, localAddr, localLen, peerAddr, peerLen).also {
            record(DriverCall.PathRetired, changingEnd(localAddr, peerAddr), it.toLong())
        }

    override fun connStreamSendStep(
        conn: QuicheConn,
        streamId: QuicStreamId,
        buf: Long,
        bufLen: Int,
        fin: Boolean,
    ): StreamSendStep {
        windowMet(conn)
        return api.connStreamSendStep(conn, streamId, buf, bufLen, fin)
    }

    /** What a write may take ends at the window, which quiche works out from what it alone sees: where a replay's differs, it says why. */
    private fun windowMet(conn: QuicheConn) {
        var index = 0L
        while (true) {
            val path = api.connPathStats(conn, index++) ?: return
            if (!path.active) continue
            if (path.cwnd != window) record(DriverCall.Window, a = path.cwnd, b = path.rtt.inWholeNanoseconds)
            window = path.cwnd
            return
        }
    }

    override fun connStreamRecvStep(
        conn: QuicheConn,
        streamId: QuicStreamId,
        buf: Long,
        bufLen: Int,
    ): StreamRecvStep =
        api.connStreamRecvStep(conn, streamId, buf, bufLen).also { step ->
            step.fold(
                more = { read -> if (read > 0) record(DriverCall.StreamRead, a = streamId.id, b = read.toLong()) },
                last = { read -> record(DriverCall.StreamRead, a = streamId.id, b = read.toLong() or FLAG) },
                nothingYet = {},
                gone = {},
                reset = { code -> record(DriverCall.StreamRead, a = streamId.id, b = code.value.inv()) },
                error = {},
            )
        }

    override fun connStreamShutdown(
        conn: QuicheConn,
        streamId: QuicStreamId,
        direction: Int,
        err: Long,
    ): Int =
        api.connStreamShutdown(conn, streamId, direction, err).also {
            record(if (direction == 0) DriverCall.StreamStopped else DriverCall.StreamReset, a = streamId.id, b = err)
        }

    override fun connStreamPriority(
        conn: QuicheConn,
        streamId: QuicStreamId,
        urgency: Int,
        incremental: Boolean,
    ): Int =
        api.connStreamPriority(conn, streamId, urgency, incremental).also {
            record(DriverCall.StreamPriority, a = streamId.id, b = urgency.toLong() or if (incremental) FLAG else 0L)
        }

    override fun connStreamCapacity(
        conn: QuicheConn,
        streamId: QuicStreamId,
    ): Long = api.connStreamCapacity(conn, streamId).also { if (it < 0L) record(DriverCall.StreamLetGo, a = streamId.id, b = it) }

    override fun connDgramSend(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int = api.connDgramSend(conn, buf, bufLen).also { record(DriverCall.DatagramOffered, a = bufLen.toLong(), b = it.toLong()) }

    override fun connDgramRecvStep(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): StreamRecvStep =
        api.connDgramRecvStep(conn, buf, bufLen).also { step ->
            step.fold(
                more = { read -> record(DriverCall.DatagramTaken, a = read.toLong()) },
                last = { read -> record(DriverCall.DatagramTaken, a = read.toLong()) },
                nothingYet = {},
                gone = {},
                reset = {},
                error = {},
            )
        }

    override fun connDgramPurgeOutgoing(conn: QuicheConn): Int =
        api.connDgramPurgeOutgoing(conn).also { if (it > 0) record(DriverCall.DatagramsPurged, a = it.toLong()) }

    override fun connResetStreamsOnEarlyDataReject(conn: QuicheConn) {
        api.connResetStreamsOnEarlyDataReject(conn)
        record(DriverCall.EarlyStreamsReset)
    }

    /** Whether the recording still says all that its edition claims. */
    private enum class Claim { Holds, Ended }

    private companion object {
        /** The bit a yes sets above a 32-bit number. */
        const val FLAG = 1L shl 32
    }
}

/**
 * Runs [compose] with this connection as its parts call it: through [RecordedCalls] when [capture] is on, and as it is when it is
 * off, and with [flight], its recorder, made before the parts whose calls it records. A traced one's recording begins with what its
 * handshake starts from, [handshake]'s first round trip and ceiling.
 */
internal inline fun QuicheConnRef.recordedAround(
    capture: TraceCapture,
    flight: ConnFlight,
    role: QuicRole,
    address: ConnAddress,
    handshake: HandshakeRule,
    clock: LoopClock,
    compose: (QuicheConnRef, ConnFlight) -> Conn,
): Conn =
    compose(
        when (capture) {
            is TraceCapture.Off -> this
            is TraceCapture.On -> {
                flight.actions.call(DriverCall.Edition, clock.now().value, 0, RECORDING_EDITION, 0L)
                flight.actions.call(DriverCall.FirstRtt, clock.now().value, 0, handshake.priorNanos(), handshake.ceilingNanos())
                QuicheConnRef(RecordedCalls(api, role, api.decodePeerKey(address.changing(role)), flight.actions, clock), handle)
            }
        },
        flight,
    )

/** The sockaddr of the end that names this connection's first path. */
internal fun ConnAddress.changing(role: QuicRole): Long =
    when (role) {
        QuicRole.Client -> local.address
        QuicRole.Server -> peer.address
    }
