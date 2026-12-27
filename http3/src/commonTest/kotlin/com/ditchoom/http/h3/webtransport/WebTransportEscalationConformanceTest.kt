@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3FrameContext
import com.ditchoom.http.h3.Http3FrameType
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.bufferOf
import com.ditchoom.http.h3.capsule
import com.ditchoom.http.h3.closeCapsule
import com.ditchoom.http.h3.dataFrame
import com.ditchoom.http.h3.utf8
import com.ditchoom.http.h3.varint
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.script
import com.ditchoom.testshared.FixtureBuffers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlin.test.AfterTest

// RFC 9114 §7.1, §7.2 and draft-ietf-webtrans-http3-17 §4.3: a frame that has no place on a session's CONNECT stream, or is
// malformed, is a connection error; a capsule that breaks the Capsule Protocol is the session's alone. Two sessions share a
// real server connection: one's peer misbehaves, and the other shows whether the connection came down with it.

/** What the connection did, and where each of its two sessions stood. */
internal data class EscalationVerdict(
    /** The code of the CONNECTION_CLOSE the connection sent, or null if it stayed up. */
    val connectionClosedWith: Long?,
    /** The session whose peer broke the rule. */
    val offender: String,
    /** The session of another peer on the same connection. */
    val bystander: String,
)

private val CONNECTION_GONE = QuicConnectionEnd.ByASide.ByPeerTransport(QuicError.NoError)

private fun frame(
    type: Long,
    payload: List<Int> = emptyList(),
) = varint(type) + varint(payload.size.toLong()) + payload

private class EscalationRow(
    val id: CaseId,
    val bytes: List<Int>,
    val fin: Boolean,
    val verdict: EscalationVerdict,
)

private fun rows(): List<EscalationRow> {
    val rows = ArrayList<EscalationRow>()

    // the connection closes: the QUIC core then ends every stream on it, so the bystander's CONNECT stream reports it
    fun connectionError(
        rule: String,
        code: Long,
        violation: Http3Violation,
        bytes: List<Int>,
        fin: Boolean = false,
        section: String = "§4.3",
    ) {
        rows +=
            EscalationRow(
                wtId(section, rule),
                bytes,
                fin,
                EscalationVerdict(
                    code,
                    SessionState.Ended(SessionOver.violated(violation)).toString(),
                    SessionState.Ended(SessionOver.connectionEnded(CONNECTION_GONE)).toString(),
                ),
            )
    }

    fun sessionError(
        rule: String,
        violation: Http3Violation,
        bytes: List<Int>,
        fin: Boolean = false,
    ) {
        rows +=
            EscalationRow(
                wtId("§6", rule),
                bytes,
                fin,
                EscalationVerdict(null, SessionState.Ended(SessionOver.violated(violation)).toString(), SessionState.Open.toString()),
            )
    }
    val unexpected = Http3ErrorCode.FRAME_UNEXPECTED
    connectionError(
        "a WT_STREAM frame on a CONNECT stream closes the connection with H3_FRAME_UNEXPECTED, ending the other session too",
        unexpected,
        Http3Violation.WebTransportH3.WebTransportStreamSignalOutOfPlace,
        frame(WebTransportWire.WT_BIDI_STREAM_SIGNAL, listOf(0)),
    )
    for (
    (name, type) in
    listOf(
        "HEADERS" to Http3FrameType.HEADERS,
        "SETTINGS" to Http3FrameType.SETTINGS,
        "GOAWAY" to Http3FrameType.GOAWAY,
        "PUSH_PROMISE" to Http3FrameType.PUSH_PROMISE,
    )
    ) {
        connectionError(
            "a $name frame on a CONNECT stream closes the connection with H3_FRAME_UNEXPECTED, ending the other session too",
            unexpected,
            Http3Violation.Placement.UnexpectedFrame(type, Http3FrameContext.WEBTRANSPORT_CONNECT_STREAM),
            frame(type, listOf(0)),
        )
    }
    connectionError(
        "a reserved HTTP/2 frame type on a CONNECT stream closes the connection with H3_FRAME_UNEXPECTED, ending the other session too",
        unexpected,
        Http3Violation.Placement.ReservedHttp2Frame(0x02),
        frame(0x02, listOf(0)),
    )
    connectionError(
        "a DATA frame the stream's FIN cuts short closes the connection with H3_FRAME_ERROR, ending the other session too",
        Http3ErrorCode.FRAME_ERROR,
        Http3Violation.Frame.FrameTruncatedAtEnd(6.bytes),
        varint(Http3FrameType.DATA) + varint(10) + listOf(0x29, 0x0a, 1, 2),
        fin = true,
        section = "§6",
    )
    sessionError(
        "a close message that is not UTF-8 resets the CONNECT stream and leaves the connection and the other session up",
        Http3Violation.WebTransportH3.WebTransportCloseReasonNotUtf8(),
        dataFrame(closeCapsule(3, utf8("ok") + listOf(0xFF))),
    )
    sessionError(
        "a close capsule too short for its code resets the CONNECT stream and leaves the connection up",
        Http3Violation.WebTransportH3.WebTransportCloseCapsuleTooShort,
        dataFrame(capsule(WebTransportWire.WT_CLOSE_SESSION, listOf(0, 0))),
    )
    sessionError(
        "a drain capsule with a value resets the CONNECT stream and leaves the connection up",
        Http3Violation.WebTransportH3.WebTransportDrainNotEmpty(1.bytes),
        dataFrame(capsule(WebTransportWire.WT_DRAIN_SESSION, listOf(1))),
    )
    sessionError(
        "a prohibited capsule resets the CONNECT stream and leaves the connection up",
        Http3Violation.WebTransportH3.WebTransportCapsuleProhibited(WebTransportWire.WT_MAX_STREAM_DATA),
        dataFrame(capsule(WebTransportWire.WT_MAX_STREAM_DATA, listOf(1))),
    )
    sessionError(
        "a capsule the FIN cuts short resets the CONNECT stream and leaves the connection up",
        Http3Violation.WebTransportH3.WebTransportCapsuleTruncated(1.bytes),
        dataFrame(listOf(0x68)),
        fin = true,
    )
    return rows
}

internal class WebTransportEscalationConformanceTest : ConformanceTable<EscalationVerdict>("webtransport-escalation") {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    override val workBudget get() = WorkBudget(base = 16, perByte = 3)

    private val table = rows()

    override val cases: List<Case<EscalationVerdict>> =
        table.map { row ->
            Case(
                row.id,
                script {
                    peer(bufferOf(ByteArray(row.bytes.size) { row.bytes[it].toByte() }))
                    if (row.fin) peerFinishes()
                },
                row.verdict,
            )
        }

    override fun observe(
        case: Case<EscalationVerdict>,
        steps: List<Step>,
    ): EscalationVerdict {
        val scope = TestScope()
        val rig = scope.serverRig(limit = WebTransportSessionLimit(2u))
        val offender = scope.open(rig.admitted(0))
        val bystander = scope.open(rig.admitted(4))
        scope.runCurrent()
        for (step in steps) {
            when (step) {
                is Step.Peer -> offender.connect.send(step.bytes.drain())
                Step.PeerFinishes -> offender.connect.fin()
                else -> error("an escalation row has bytes and a FIN")
            }
            scope.runCurrent()
        }
        val closed = if (rig.connection.closeErrorCode.isCompleted) rig.connection.closeErrorCode.getCompleted() else null
        if (closed != null) {
            // What the QUIC core does when a connection closes: every stream on it ends, the session's CONNECT stream with it.
            bystander.connect.connectionGone(CONNECTION_GONE)
            scope.runCurrent()
        }
        val verdict = EscalationVerdict(closed, offender.core.state().toString(), bystander.core.state().toString())
        scope.cancel()
        return verdict
    }

    private fun ReadBuffer.drain(): List<Int> = List(remaining()) { readByte().toInt() and 0xFF }
}
