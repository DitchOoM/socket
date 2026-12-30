package com.ditchoom.quic.quiche.tape

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseFrameType
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.MigrateOutcome
import com.ditchoom.quic.quiche.NextStream
import com.ditchoom.quic.quiche.OwnIdFacts
import com.ditchoom.quic.quiche.PathIdLimit
import com.ditchoom.quic.quiche.PathOpening
import com.ditchoom.quic.quiche.PeerTransportParams
import com.ditchoom.quic.quiche.ProbeOutcome
import com.ditchoom.quic.quiche.QuicConnStats
import com.ditchoom.quic.quiche.QuicPathStats
import com.ditchoom.quic.quiche.QuicheAccept
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuicheNumber
import com.ditchoom.quic.quiche.QuichePathEventType
import com.ditchoom.quic.quiche.QuichePeerClose
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.QuicheSendInfo
import com.ditchoom.quic.quiche.QuicheStreamIter
import com.ditchoom.quic.quiche.StreamRecvResult
import com.ditchoom.quic.quiche.StreamRecvStep
import com.ditchoom.quic.quiche.StreamSendResult
import com.ditchoom.quic.quiche.StreamSendStep
import com.ditchoom.quic.quiche.version
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

// How each type the interfaces take and give is written into a tape (Tape.arg / Tape.answer) and read back (Cursor).
// Each type is a fixed number of words, so a record needs no tags.

internal fun Tape.answer(v: QuicheConn) = answer(v.handle)

internal fun Tape.answer(v: QuicheConfig) = answer(v.handle)

internal fun Tape.answer(v: QuicheSendInfo) = answer(v.handle)

internal fun Tape.answer(v: QuicheRecvInfo) = answer(v.handle)

internal fun Tape.answer(v: QuicheStreamIter) = answer(v.handle)

internal fun Tape.answer(v: QuicheAccept) =
    when (v) {
        is QuicheAccept.Made -> answer(v.conn.handle)
        QuicheAccept.Refused -> answer(0L)
    }

internal fun Tape.answer(v: StreamRecvResult) {
    when (v) {
        is StreamRecvResult.Data -> {
            answer(0L)
            answer(v.bytesRead.toLong())
            answer(v.fin)
        }
        StreamRecvResult.Done -> {
            answer(1L)
            answer(0L)
            answer(0L)
        }
        is StreamRecvResult.Error -> {
            answer(2L)
            answer(v.code.toLong())
            answer(0L)
        }
        is StreamRecvResult.Reset -> {
            answer(3L)
            answer(v.applicationErrorCode.value)
            answer(0L)
        }
        StreamRecvResult.ConnectionGone -> {
            answer(4L)
            answer(0L)
            answer(0L)
        }
    }
}

internal fun Tape.answer(v: StreamSendResult) {
    answer(v.result.toLong())
    answer(v.errorCode?.value ?: -1L)
}

internal fun Tape.answer(v: StreamRecvStep) = answer(v.packed())

internal fun Tape.answer(v: StreamSendStep) = answer(v.packed())

internal fun Tape.answer(v: NextStream) = answer(v.id())

internal fun Tape.answer(v: QuicStreamId?) = answer(v?.id ?: -1L)

internal fun Tape.answer(v: Duration?) = answer(v?.inWholeNanoseconds ?: Long.MIN_VALUE)

internal fun Tape.answer(v: OwnIdFacts) = answer(v.bits)

internal fun Tape.answer(v: PathIdLimit) = answer(v.raw)

internal fun Tape.answer(v: PathOpening) = answer(v.raw)

internal fun Tape.answer(v: QuicheNumber) = answer(v.raw)

internal fun Tape.answer(v: QuichePathEventType?) = answer(if (v == null) 0L else v.ordinal + 1L)

internal fun Tape.answer(v: QuicError?) {
    answer(v != null)
    answer(v is QuicError.ApplicationError)
    answer(v?.code ?: 0L)
}

internal fun Tape.answer(v: QuichePeerClose) {
    when (v) {
        QuichePeerClose.NotClosed -> {
            answer(0L)
            answer(0L)
            answer(0L)
            answer(0L)
            answer(0L)
        }
        is QuichePeerClose.Transport -> {
            answer(1L)
            answer(v.error.code)
            answer(v.frame is QuicCloseFrameType.Named)
            answer((v.frame as? QuicCloseFrameType.Named)?.type ?: 0L)
            answer(v.reasonLength)
        }
        is QuichePeerClose.Application -> {
            answer(2L)
            answer(v.code.value)
            answer(0L)
            answer(0L)
            answer(v.reasonLength)
        }
    }
}

internal fun Tape.answer(v: ProbeOutcome) {
    when (v) {
        is ProbeOutcome.Probed -> {
            answer(0L)
            answer(v.dcidSeq)
        }
        is ProbeOutcome.Rejected -> {
            answer(1L)
            answer(v.code.toLong())
        }
    }
}

internal fun Tape.answer(v: MigrateOutcome) {
    when (v) {
        is MigrateOutcome.Migrated -> {
            answer(0L)
            answer(v.dcidSeq)
        }
        is MigrateOutcome.Rejected -> {
            answer(1L)
            answer(v.code.toLong())
        }
    }
}

internal fun Tape.answer(v: QuicConnStats?) {
    answer(v != null)
    answer(v?.recv ?: 0L)
    answer(v?.sent ?: 0L)
    answer(v?.lost ?: 0L)
    answer(v?.spuriousLost ?: 0L)
    answer(v?.retrans ?: 0L)
    answer(v?.sentBytes ?: 0L)
    answer(v?.recvBytes ?: 0L)
    answer(v?.ackedBytes ?: 0L)
    answer(v?.lostBytes ?: 0L)
    answer(v?.streamRetransBytes ?: 0L)
    answer(v?.dgramRecv ?: 0L)
    answer(v?.dgramSent ?: 0L)
    answer(v?.pathsCount ?: 0L)
}

internal fun Tape.answer(v: PeerKey) {
    answer(v.version.toLong())
    answer(v.port.toLong())
    answer(v.hi)
    answer(v.lo)
}

internal fun Tape.answer(v: QuicPathStats?) {
    answer(v != null)
    answer(v?.local ?: PeerKey.Unknown)
    answer(v?.remote ?: PeerKey.Unknown)
    answer(v?.validationState ?: 0L)
    answer(v?.active ?: false)
    answer(v?.recv ?: 0L)
    answer(v?.sent ?: 0L)
    answer(v?.lost ?: 0L)
    answer(v?.retrans ?: 0L)
    answer(v?.totalPtoCount ?: 0L)
    answer(v?.rtt?.inWholeNanoseconds ?: 0L)
    answer(v?.minRtt?.inWholeNanoseconds ?: 0L)
    answer(v?.maxRtt?.inWholeNanoseconds ?: 0L)
    answer(v?.rttvar?.inWholeNanoseconds ?: 0L)
    answer(v?.cwnd ?: 0L)
    answer(v?.sentBytes ?: 0L)
    answer(v?.recvBytes ?: 0L)
    answer(v?.lostBytes ?: 0L)
    answer(v?.streamRetransBytes ?: 0L)
    answer(v?.pmtu ?: 0L)
    answer(v?.deliveryRate ?: 0L)
}

internal fun Tape.answer(v: PeerTransportParams) {
    when (v) {
        PeerTransportParams.NotYetNegotiated -> {
            answer(0L)
            repeat(PEER_PARAMS_FIELDS) { answer(0L) }
        }
        is PeerTransportParams.Negotiated -> {
            answer(1L)
            answer(v.maxIdleTimeoutMillis)
            answer(v.maxUdpPayloadSize)
            answer(v.initialMaxData)
            answer(v.initialMaxStreamDataBidiLocal)
            answer(v.initialMaxStreamDataBidiRemote)
            answer(v.initialMaxStreamDataUni)
            answer(v.initialMaxStreamsBidi)
            answer(v.initialMaxStreamsUni)
            answer(v.ackDelayExponent)
            answer(v.maxAckDelayMillis)
            answer(v.disableActiveMigration)
            answer(v.activeConnIdLimit)
            answer(v.maxDatagramFrameSize)
        }
    }
}

private const val PEER_PARAMS_FIELDS = 13

/** Reads the answer words of one record, in the order [Tape.answer] wrote them. */
internal class Cursor(
    private val record: TapeRecord,
) {
    private var at = 0

    private fun next(): Long = record.answer(at++)

    fun long(): Long = next()

    fun int(): Int = next().toInt()

    fun bool(): Boolean = next() != 0L

    fun conn() = QuicheConn(next())

    fun config() = QuicheConfig(next())

    fun sendInfo() = QuicheSendInfo(next())

    fun recvInfo() = QuicheRecvInfo(next())

    fun streamIter() = QuicheStreamIter(next())

    fun accept(): QuicheAccept = QuicheAccept.of(next())

    fun streamRecvResult(): StreamRecvResult {
        val kind = next()
        val a = next()
        val b = next() != 0L
        return when (kind) {
            0L -> StreamRecvResult.Data(a.toInt(), b)
            1L -> StreamRecvResult.Done
            2L -> StreamRecvResult.Error(a.toInt())
            3L -> StreamRecvResult.Reset(QuicAppErrorCode(a))
            else -> StreamRecvResult.ConnectionGone
        }
    }

    fun streamSendResult(): StreamSendResult {
        val result = next().toInt()
        val code = next()
        return StreamSendResult(result, if (code < 0) null else QuicAppErrorCode(code))
    }

    fun streamRecvStep(): StreamRecvStep {
        val packed = next()
        return when (packed ushr 62) {
            0L -> StreamRecvStep.data((packed and StreamRecvStep.BYTES).toInt(), packed and StreamRecvStep.FIN != 0L)
            1L -> StreamRecvStep.Gone
            2L -> StreamRecvStep.reset(QuicAppErrorCode(packed and StreamRecvStep.PAYLOAD))
            else -> StreamRecvStep.error(packed.toInt())
        }
    }

    fun streamSendStep(): StreamSendStep {
        val packed = next()
        return when (packed ushr 62) {
            0L -> StreamSendStep.taken(packed.toInt())
            1L -> StreamSendStep.stopped(QuicAppErrorCode(packed and StreamSendStep.PAYLOAD))
            2L -> StreamSendStep.reset(QuicAppErrorCode(packed and StreamSendStep.PAYLOAD))
            else -> StreamSendStep.error(packed.toInt())
        }
    }

    fun nextStream(): NextStream {
        val id = next()
        return if (id < 0) NextStream.End else NextStream.of(QuicStreamId(id))
    }

    fun streamIdOrNull(): QuicStreamId? {
        val id = next()
        return if (id < 0) null else QuicStreamId(id)
    }

    fun durationOrNull(): Duration? {
        val nanos = next()
        return if (nanos == Long.MIN_VALUE) null else nanos.nanoseconds
    }

    fun ownIdFacts() = OwnIdFacts(next())

    fun pathIdLimit() = PathIdLimit(next())

    fun pathOpening() = PathOpening(next())

    fun quicheNumber() = QuicheNumber(next())

    fun pathEventOrNull(): QuichePathEventType? {
        val v = next()
        return if (v == 0L) null else QuichePathEventType.entries[(v - 1).toInt()]
    }

    fun errorOrNull(): QuicError? {
        val present = next() != 0L
        val app = next() != 0L
        val code = next()
        return when {
            !present -> null
            app -> QuicError.ApplicationError(code)
            else -> QuicError.fromTransportCode(code)
        }
    }

    fun peerClose(): QuichePeerClose {
        val kind = next()
        val code = next()
        val named = next() != 0L
        val frame = next()
        val reason = next().toInt()
        return when (kind) {
            1L ->
                QuichePeerClose.Transport(
                    QuicError.fromTransportCode(code),
                    if (named) QuicCloseFrameType.Named(frame) else QuicCloseFrameType.NotNamed,
                    reason,
                )
            2L -> QuichePeerClose.Application(QuicAppErrorCode(code), reason)
            else -> QuichePeerClose.NotClosed
        }
    }

    fun probe(): ProbeOutcome {
        val kind = next()
        val v = next()
        return if (kind == 0L) ProbeOutcome.Probed(v) else ProbeOutcome.Rejected(v.toInt())
    }

    fun migrate(): MigrateOutcome {
        val kind = next()
        val v = next()
        return if (kind == 0L) MigrateOutcome.Migrated(v) else MigrateOutcome.Rejected(v.toInt())
    }

    fun connStatsOrNull(): QuicConnStats? {
        val present = next() != 0L
        val s = QuicConnStats(next(), next(), next(), next(), next(), next(), next(), next(), next(), next(), next(), next(), next())
        return if (present) s else null
    }

    fun peerKey(): PeerKey {
        val version = next()
        val port = next().toInt()
        val hi = next()
        val lo = next()
        return when (version) {
            4L -> PeerKey.v4(port, lo)
            6L -> PeerKey.v6(port, hi, lo)
            else -> PeerKey.Unknown
        }
    }

    fun pathStatsOrNull(): QuicPathStats? {
        val present = next() != 0L
        val s =
            QuicPathStats(
                local = peerKey(),
                remote = peerKey(),
                validationState = next(),
                active = next() != 0L,
                recv = next(),
                sent = next(),
                lost = next(),
                retrans = next(),
                totalPtoCount = next(),
                rtt = next().nanoseconds,
                minRtt = next().nanoseconds,
                maxRtt = next().nanoseconds,
                rttvar = next().nanoseconds,
                cwnd = next(),
                sentBytes = next(),
                recvBytes = next(),
                lostBytes = next(),
                streamRetransBytes = next(),
                pmtu = next(),
                deliveryRate = next(),
            )
        return if (present) s else null
    }

    fun peerParams(): PeerTransportParams {
        val negotiated = next() != 0L
        val p =
            PeerTransportParams.Negotiated(
                maxIdleTimeoutMillis = next(),
                maxUdpPayloadSize = next(),
                initialMaxData = next(),
                initialMaxStreamDataBidiLocal = next(),
                initialMaxStreamDataBidiRemote = next(),
                initialMaxStreamDataUni = next(),
                initialMaxStreamsBidi = next(),
                initialMaxStreamsUni = next(),
                ackDelayExponent = next(),
                maxAckDelayMillis = next(),
                disableActiveMigration = next() != 0L,
                activeConnIdLimit = next(),
                maxDatagramFrameSize = next(),
            )
        return if (negotiated) p else PeerTransportParams.NotYetNegotiated
    }
}
