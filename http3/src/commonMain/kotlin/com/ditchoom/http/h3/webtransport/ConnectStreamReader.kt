@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.http.h3.BehindCapsule
import com.ditchoom.http.h3.CapsuleRules
import com.ditchoom.http.h3.CapsuleStreamEnd
import com.ditchoom.http.h3.CapsuleStreamReader
import com.ditchoom.http.h3.CapsuleTaken
import com.ditchoom.http.h3.CapsuleTurn
import com.ditchoom.http.h3.Http3FrameContext
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.quic.QuicReadSeam
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi

/** Reads a session's CONNECT stream: [CapsuleStreamReader] with WebTransport's rules. One coroutine reads; [release] returns what it holds. */
internal class ConnectStreamReader(
    receive: QuicReadSeam,
    pool: BufferPool,
    clock: Clock,
) {
    private val reader = CapsuleStreamReader(receive, pool, clock, WebTransportCapsules)

    /** Reads until a capsule this side acts on, or the session's end. */
    suspend fun next(): ConnectRead = reader.next()

    /** Gives back every byte held. */
    fun release() = reader.release()
}

/**
 * What a session makes of its CONNECT stream's capsules (draft-ietf-webtrans-http3-17 section 6): WT_CLOSE_SESSION is held, at most 1028
 * bytes of value; WT_DRAIN_SESSION is answered; a datagram and the flow-control capsules are known and not used.
 */
private object WebTransportCapsules : CapsuleRules<ConnectRead> {
    private const val CLOSE_CODE_BYTES = 4L

    /** WT_STREAM only opens a stream. */
    override fun refusesFrame(type: Long): Boolean = type == WebTransportWire.WT_BIDI_STREAM_SIGNAL

    override fun begins(
        type: Long,
        length: Long,
    ): CapsuleTurn<ConnectRead> =
        when {
            type == WebTransportWire.WT_CLOSE_SESSION -> close(length)
            WebTransportWire.isProhibitedCapsule(
                type,
            ) -> CapsuleTurn.Answer(violated(Http3Violation.WebTransportH3.WebTransportCapsuleProhibited(type)))
            type == WebTransportWire.WT_DRAIN_SESSION ->
                if (length == 0L) {
                    CapsuleTurn.SkipThenAnswer(ConnectRead.Drain)
                } else {
                    CapsuleTurn.Answer(violated(Http3Violation.WebTransportH3.WebTransportDrainNotEmpty(length.bytes)))
                }
            type == WebTransportWire.DATAGRAM_CAPSULE || WebTransportWire.isFlowControlCapsule(type) -> CapsuleTurn.SkipKnown
            else -> CapsuleTurn.SkipUnknown
        }

    private fun close(length: Long): CapsuleTurn<ConnectRead> {
        if (length < CLOSE_CODE_BYTES) return CapsuleTurn.Answer(violated(Http3Violation.WebTransportH3.WebTransportCloseCapsuleTooShort))
        val reasonBytes = length - CLOSE_CODE_BYTES
        if (reasonBytes > WebTransportWire.MAX_CLOSE_REASON_BYTES) {
            return CapsuleTurn.Answer(violated(Http3Violation.WebTransportH3.WebTransportCloseReasonTooLong(reasonBytes.bytes)))
        }
        return CapsuleTurn.Hold
    }

    /** Only WT_CLOSE_SESSION is held. The owner stops reading once the session has ended, so nothing may stand [behind] it. */
    override fun whole(
        type: Long,
        capsules: StreamProcessor,
        header: Int,
        length: Int,
        behind: BehindCapsule,
    ): CapsuleTaken<ConnectRead> {
        val info =
            try {
                (WebTransportWire.nextCapsule(capsules) as CapsuleParse.Close).info
            } catch (notUtf8: Http3StreamException) {
                return CapsuleTaken.Answer(violated(Http3Violation.WebTransportH3.WebTransportCloseReasonNotUtf8()))
            }
        return when (behind) {
            BehindCapsule.Bytes -> CapsuleTaken.Answer(violated(Http3Violation.WebTransportH3.WebTransportBytesAfterClose))
            BehindCapsule.Nothing -> CapsuleTaken.Answer(ConnectRead.Over(SessionOver.peerClosed(info.code.toUInt(), info.reason)))
        }
    }

    override fun over(end: CapsuleStreamEnd): ConnectRead =
        when (end) {
            CapsuleStreamEnd.Finished -> ConnectRead.Over(SessionOver.peerClosed(0u, ""))
            is CapsuleStreamEnd.Reset -> ConnectRead.Over(SessionOver.peerReset(end.code))
            is CapsuleStreamEnd.ConnectionEnded -> ConnectRead.Over(SessionOver.connectionEnded(end.end))
            is CapsuleStreamEnd.CapsuleCut -> violated(Http3Violation.WebTransportH3.WebTransportCapsuleTruncated(end.bytes))
            is CapsuleStreamEnd.FrameOutOfPlace ->
                violated(
                    if (end.wireType == WebTransportWire.WT_BIDI_STREAM_SIGNAL) {
                        Http3Violation.WebTransportH3.WebTransportStreamSignalOutOfPlace
                    } else {
                        Http3Violation.Placement.UnexpectedFrame(end.wireType, Http3FrameContext.WEBTRANSPORT_CONNECT_STREAM)
                    },
                )
            is CapsuleStreamEnd.Framing -> violated(end.violation)
        }

    private fun violated(rule: Http3Violation): ConnectRead = ConnectRead.Violated(rule)
}
