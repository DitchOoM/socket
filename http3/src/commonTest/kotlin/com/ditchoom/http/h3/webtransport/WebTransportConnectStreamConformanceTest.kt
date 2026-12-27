@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.http.h3.CountedPool
import com.ditchoom.http.h3.EndpointDid
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3FrameContext
import com.ditchoom.http.h3.Http3FrameType
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.TrackingBuffers
import com.ditchoom.http.h3.bufferOf
import com.ditchoom.http.h3.capsule
import com.ditchoom.http.h3.closeCapsule
import com.ditchoom.http.h3.dataFrame
import com.ditchoom.http.h3.drainCapsule
import com.ditchoom.http.h3.runSession
import com.ditchoom.http.h3.utf8
import com.ditchoom.http.h3.varint
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.HeldBudget
import com.ditchoom.sansio.testkit.conformance.HeldBuffers
import com.ditchoom.sansio.testkit.conformance.Split
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.script
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent

// WebTransport over HTTP/3, a session's CONNECT stream (draft-ietf-webtrans-http3-17 §4.7, §5, §6) and the Capsule Protocol
// it carries (RFC 9297 §3): the bytes of the stream as the peer's QUIC stream delivers them, cut at every split, played on the
// real session engine over a scripted stream. One row per rule; the verdict is where the session ended up and what this side
// wrote to the stream.

/** Where a session stood after a row's script, what this side wrote to the CONNECT stream, and whether it kept any buffer. */
internal data class ConnectVerdict(
    /** As it tells of itself: an end is its codes and texts, not an object. */
    val state: String,
    val wrote: List<EndpointDid>,
    /** Pool buffers still out once the session had ended (0 when it had not: a reader mid-capsule holds its bytes). */
    val leaked: Int,
    /** The connection error the session handed to its connection, or null if the violation (if any) was the session's alone. */
    val escalated: Http3Violation? = null,
)

internal fun wtId(
    section: String,
    rule: String,
) = CaseId.Draft("draft-ietf-webtrans-http3-17", section, rule)

private fun capsuleId(
    section: String,
    rule: String,
) = CaseId.Rfc(9297, section, rule)

private val GONE = WebTransportWire.WT_SESSION_GONE

private val open = ConnectVerdict(SessionState.Open.toString(), emptyList(), 0)

private fun draining() = ConnectVerdict(SessionState.Draining.toString(), emptyList(), 0)

private fun closedByPeer(
    code: UInt,
    reason: String = "",
) = ConnectVerdict(
    SessionState.Ended(SessionOver.peerClosed(code, reason)).toString(),
    listOf(EndpointDid.Finished, EndpointDid.Stopped(GONE)),
    0,
)

private fun violated(
    violation: Http3Violation,
    code: Long = Http3ErrorCode.MESSAGE_ERROR,
    /** The connection error the session hands its connection: set for a frame error, which is the connection's (RFC 9114 §7.1, §7.2). */
    escalated: Http3Violation? = null,
) = ConnectVerdict(
    SessionState.Ended(SessionOver.violated(violation)).toString(),
    listOf(EndpointDid.Reset(code), EndpointDid.Stopped(code)),
    0,
    escalated,
)

/** A varint of [value] written in exactly [width] bytes (RFC 9000 §16: an encoder need not use the shortest form). */
private fun wide(
    value: Long,
    width: Int,
): List<Int> {
    val prefix =
        when (width) {
            1 -> 0x00
            2 -> 0x40
            4 -> 0x80
            else -> 0xC0
        }
    return (width - 1 downTo 0).map { shift ->
        val byte = ((value shr (8 * shift)) and 0xFF).toInt()
        if (shift == width - 1) byte or prefix else byte
    }
}

private fun frame(
    type: Long,
    payload: List<Int> = emptyList(),
) = varint(type) + varint(payload.size.toLong()) + payload

/** One scripted event of a row, in the order the peer does it. */
private sealed interface Event {
    class Bytes(
        val bytes: List<Int>,
    ) : Event

    data object Fin : Event

    data object ConnectionLost : Event
}

private class Row(
    val id: CaseId,
    val events: List<Event>,
    val verdict: ConnectVerdict,
    /** A row whose bytes only count as "after the close" when they arrive in the read that brought the close: the offset where a cut would put them in the next read. */
    val readBoundary: Int? = null,
)

private class Rows {
    val rows = ArrayList<Row>()

    fun row(
        id: CaseId,
        verdict: ConnectVerdict,
        readBoundary: Int? = null,
        events: MutableList<Event>.() -> Unit,
    ) {
        rows += Row(id, buildList(events), verdict, readBoundary)
    }
}

private fun MutableList<Event>.bytes(vararg parts: List<Int>) {
    add(Event.Bytes(parts.toList().flatten()))
}

private fun MutableList<Event>.fin() {
    add(Event.Fin)
}

private fun rows(): List<Row> {
    val all = Rows()
    with(all) {
        // ---- RFC 9297 §3.2: the Capsule Protocol's framing -------------------------------------------------------
        row(capsuleId("3.2", "an unknown capsule type is silently dropped and the next capsule parsed"), draining()) {
            bytes(dataFrame(capsule(0x29, listOf(1, 2, 3)) + drainCapsule))
        }
        row(capsuleId("3.2", "an unknown capsule with an empty value is skipped"), draining()) {
            bytes(dataFrame(capsule(0x2a, emptyList()) + drainCapsule))
        }
        row(capsuleId("3.2", "an unknown capsule type of the largest varint is skipped by its length"), draining()) {
            bytes(dataFrame(capsule(0x3FFF_FFFF_FFFF_FFFFL, listOf(9, 9, 9, 9, 9)) + drainCapsule))
        }
        row(capsuleId("3.2", "an unknown capsule longer than any one read is skipped as it arrives"), draining()) {
            bytes(dataFrame(capsule(0x29, List(3000) { it and 0x7F }) + drainCapsule))
        }
        row(capsuleId("3.2", "an unknown capsule declaring 2^40 bytes is skipped without being held: the session stays open"), open) {
            bytes(dataFrame(varint(0x29) + varint(1L shl 40) + List(100) { 1 }))
        }
        row(
            capsuleId("3.2", "the DATAGRAM capsule (type 0) is skipped on a WebTransport CONNECT stream, whose datagrams are QUIC's"),
            draining(),
        ) {
            bytes(dataFrame(capsule(0x00, listOf(0, 1, 2, 3)) + drainCapsule))
        }
        row(capsuleId("1.2", "Type and Length need not use the shortest varint form"), draining()) {
            bytes(dataFrame(wide(WebTransportWire.WT_DRAIN_SESSION, 4) + wide(0, 8)))
        }
        row(capsuleId("1.2", "a close capsule's Type and Length may be written wide"), closedByPeer(7u, "wide")) {
            bytes(dataFrame(wide(WebTransportWire.WT_CLOSE_SESSION, 8) + wide(8, 2) + listOf(0, 0, 0, 7) + utf8("wide")))
        }
        row(capsuleId("3.2", "a capsule may span HTTP/3 DATA frames"), closedByPeer(0x1234_5678u, "split")) {
            val whole = closeCapsule(0x1234_5678, utf8("split"))
            bytes(dataFrame(whole.take(3)), dataFrame(whole.drop(3).take(2)), dataFrame(whole.drop(5)))
        }
        row(capsuleId("3.2", "several capsules in one DATA frame are each handled"), draining()) {
            bytes(dataFrame(capsule(0x29, listOf(1)) + capsule(0x2b, listOf(2, 3)) + drainCapsule))
        }
        row(capsuleId("3.2", "an empty DATA frame between capsules carries nothing"), draining()) {
            bytes(dataFrame(emptyList()), dataFrame(drainCapsule), dataFrame(emptyList()))
        }
        row(
            capsuleId(
                "3.2",
                "capsule types that exist only over HTTP/2 (PADDING, WT_STREAM, WT_RESET_STREAM, WT_STOP_SENDING) are unknown here and skipped",
            ),
            draining(),
        ) {
            for (type in listOf(
                0x190B4D38L,
                0x190B4D39L,
                0x190B4D3AL,
                0x190B4D3BL,
                0x190B4D3CL,
            )) {
                bytes(dataFrame(capsule(type, listOf(1, 2, 3))))
            }
            bytes(dataFrame(drainCapsule))
        }

        // ---- RFC 9297 §3.3: a malformed or truncated capsule is a malformed message -------------------------------
        row(
            capsuleId("3.3", "the stream's FIN inside a capsule header is a malformed message"),
            violated(Http3Violation.WebTransportH3.WebTransportCapsuleTruncated(1.bytes)),
        ) {
            bytes(dataFrame(listOf(0x68)))
            fin()
        }
        row(
            capsuleId("3.3", "the stream's FIN inside a close capsule's value is a malformed message"),
            violated(Http3Violation.WebTransportH3.WebTransportCapsuleTruncated(5.bytes)),
        ) {
            bytes(dataFrame(closeCapsule(7, utf8("bye")).take(5)))
            fin()
        }
        row(
            capsuleId("3.3", "the stream's FIN inside a skipped capsule's value is a malformed message"),
            violated(Http3Violation.WebTransportH3.WebTransportCapsuleTruncated(6.bytes)),
        ) {
            bytes(dataFrame(varint(0x29) + varint(10) + listOf(1, 2, 3, 4)))
            fin()
        }
        row(
            capsuleId("3.3", "the stream's FIN inside a DATA frame is a frame error"),
            violated(
                Http3Violation.Frame.FrameTruncatedAtEnd(6.bytes),
                Http3ErrorCode.FRAME_ERROR,
                Http3Violation.Frame.FrameTruncatedAtEnd(6.bytes),
            ),
        ) {
            bytes(varint(Http3FrameType.DATA) + varint(10) + listOf(0x29, 0x0a, 1, 2))
            fin()
        }
        row(
            wtId("§4.7", "a WT_DRAIN_SESSION carries no value: Length is 0"),
            violated(Http3Violation.WebTransportH3.WebTransportDrainNotEmpty(3.bytes)),
        ) {
            bytes(dataFrame(capsule(WebTransportWire.WT_DRAIN_SESSION, listOf(1, 2, 3))))
        }

        // ---- draft-17 §4.7: WT_DRAIN_SESSION --------------------------------------------------------------------
        row(
            wtId("§4.7", "a WT_DRAIN_SESSION from the peer asks the application to wind the session down, which stays usable"),
            draining(),
        ) {
            bytes(dataFrame(drainCapsule))
        }
        row(wtId("§4.7", "a session that drained may still be closed by the peer"), closedByPeer(1u)) {
            bytes(dataFrame(drainCapsule), dataFrame(closeCapsule(1)))
        }
        row(wtId("§4.7", "a drain asked twice is one drain"), draining()) {
            bytes(dataFrame(drainCapsule + drainCapsule))
        }

        // ---- draft-17 §6: WT_CLOSE_SESSION and session termination ------------------------------------------------
        row(
            wtId("§6", "a close capsule of a code and no message ends the session; this side finishes and stops reading"),
            closedByPeer(0x2au),
        ) {
            bytes(dataFrame(closeCapsule(0x2a)))
        }
        row(wtId("§6", "the 32-bit Application Error Code is carried whole"), closedByPeer(0xFFFF_FFFFu, "bye")) {
            bytes(dataFrame(closeCapsule(0xFFFF_FFFFL, utf8("bye"))))
        }
        row(wtId("§6", "the message is UTF-8, multi-byte characters included"), closedByPeer(3u, "é€😀")) {
            bytes(dataFrame(closeCapsule(3, utf8("é€😀"))))
        }
        row(wtId("§6", "a message of exactly 1024 bytes is accepted"), closedByPeer(3u, "a".repeat(1024))) {
            bytes(dataFrame(closeCapsule(3, utf8("a".repeat(1024)))))
        }
        row(
            wtId("§6", "a message over 1024 bytes: the receiver resets the stream with H3_MESSAGE_ERROR"),
            violated(Http3Violation.WebTransportH3.WebTransportCloseReasonTooLong(1025.bytes)),
        ) {
            bytes(dataFrame(closeCapsule(3, utf8("a".repeat(1025)))))
        }
        row(
            wtId("§6", "a message over 1024 bytes is refused from its Length, before the bytes arrive"),
            violated(Http3Violation.WebTransportH3.WebTransportCloseReasonTooLong(((1L shl 40) - 4).bytes)),
        ) {
            bytes(dataFrame(varint(WebTransportWire.WT_CLOSE_SESSION) + varint(1L shl 40)))
        }
        for (
        (name, reason) in
        listOf(
            "a lone 0xFF" to listOf(0xFF),
            "an overlong NUL" to listOf(0xC0, 0x80),
            "a UTF-16 surrogate" to listOf(0xED, 0xA0, 0x80),
            "a code point above U+10FFFF" to listOf(0xF4, 0x90, 0x80, 0x80),
            "a sequence cut short" to listOf(0xE2, 0x82),
            "a lone continuation byte" to listOf(0x80),
        )
        ) {
            row(
                wtId("§6", "a message that is not UTF-8 ($name): the receiver resets the stream with H3_MESSAGE_ERROR"),
                violated(Http3Violation.WebTransportH3.WebTransportCloseReasonNotUtf8()),
            ) {
                bytes(dataFrame(closeCapsule(3, utf8("ok") + reason)))
            }
        }
        for (length in 0..3) {
            row(
                wtId("§6", "a close capsule whose value is $length bytes has no room for its 4-byte code"),
                violated(Http3Violation.WebTransportH3.WebTransportCloseCapsuleTooShort),
            ) {
                bytes(dataFrame(capsule(WebTransportWire.WT_CLOSE_SESSION, List(length) { 0 })))
            }
        }
        row(wtId("§6", "a clean FIN with no capsule is a close with code 0 and no message"), closedByPeer(0u)) {
            fin()
        }
        row(wtId("§6", "a FIN after the close capsule is the stream's clean end"), closedByPeer(9u, "done")) {
            bytes(dataFrame(closeCapsule(9, utf8("done"))))
            fin()
        }
        val closeThenData = dataFrame(closeCapsule(9, utf8("done")))
        row(
            wtId("§6", "stream data after the close capsule, in the read that brought it: the stream is reset with H3_MESSAGE_ERROR"),
            violated(Http3Violation.WebTransportH3.WebTransportBytesAfterClose),
            readBoundary = closeThenData.size,
        ) {
            bytes(closeThenData, dataFrame(listOf(1)))
        }
        row(
            wtId("§6", "a second capsule after the close capsule, in one DATA frame: the stream is reset with H3_MESSAGE_ERROR"),
            violated(Http3Violation.WebTransportH3.WebTransportBytesAfterClose),
        ) {
            bytes(dataFrame(closeCapsule(9) + drainCapsule))
        }
        row(
            wtId("§6", "an empty DATA frame after the close capsule, in the read that brought it, is stream data after the close"),
            violated(Http3Violation.WebTransportH3.WebTransportBytesAfterClose),
            readBoundary = closeThenData.size,
        ) {
            bytes(closeThenData, dataFrame(emptyList()))
        }
        row(
            wtId(
                "§6",
                "bytes that arrive after the session has ended are not read: it ended by the peer's close and STOP_SENDING told the peer so",
            ),
            closedByPeer(9u, "done"),
        ) {
            bytes(closeThenData)
            bytes(dataFrame(listOf(1)))
        }
        row(wtId("§6", "the connection ending under the session ends it with the connection's end and writes nothing"), connectionEnded()) {
            add(Event.ConnectionLost)
        }

        // ---- draft-17 §5: flow control is not negotiated, so its capsules are ignored; two are prohibited ----------
        for (
        (name, type) in
        listOf(
            "WT_MAX_DATA" to WebTransportWire.WT_MAX_DATA,
            "WT_MAX_STREAMS (bidirectional)" to WebTransportWire.WT_MAX_STREAMS_BIDI,
            "WT_MAX_STREAMS (unidirectional)" to WebTransportWire.WT_MAX_STREAMS_UNI,
            "WT_DATA_BLOCKED" to WebTransportWire.WT_DATA_BLOCKED,
            "WT_STREAMS_BLOCKED (bidirectional)" to WebTransportWire.WT_STREAMS_BLOCKED_BIDI,
            "WT_STREAMS_BLOCKED (unidirectional)" to WebTransportWire.WT_STREAMS_BLOCKED_UNI,
        )
        ) {
            row(wtId("§5.1", "$name is ignored when flow control is not enabled"), draining()) {
                bytes(dataFrame(capsule(type, varint(1_000_000)) + drainCapsule))
            }
            row(wtId("§5.1", "$name is ignored when flow control is not enabled, whatever its value holds"), draining()) {
                bytes(dataFrame(capsule(type, emptyList()) + capsule(type, listOf(0xC0, 1, 2, 3, 4, 5, 6, 7, 8, 9)) + drainCapsule))
            }
        }
        row(
            wtId("§5.1", "WT_MAX_STREAMS above 2^60 is ignored when flow control is not enabled, not a WT_FLOW_CONTROL_ERROR"),
            draining(),
        ) {
            bytes(dataFrame(capsule(WebTransportWire.WT_MAX_STREAMS_BIDI, varint((1L shl 60) + 1)) + drainCapsule))
        }
        for (
        (name, type) in
        listOf(
            "WT_MAX_STREAM_DATA" to WebTransportWire.WT_MAX_STREAM_DATA,
            "WT_STREAM_DATA_BLOCKED" to WebTransportWire.WT_STREAM_DATA_BLOCKED,
        )
        ) {
            row(
                wtId("§5.4", "$name is prohibited over HTTP/3: receiving it is a session error"),
                violated(Http3Violation.WebTransportH3.WebTransportCapsuleProhibited(type)),
            ) {
                bytes(dataFrame(capsule(type, varint(100))))
            }
        }

        // ---- RFC 9114 §7.2, §9 and draft-17 §4.3: frames on the CONNECT stream --------------------------------------
        row(wtId("§4.3", "a frame of an unknown type is skipped, with and without a payload (RFC 9114 §9)"), draining()) {
            bytes(frame(0x21), frame(0x40 + 0x21, listOf(1, 2, 3)), dataFrame(drainCapsule))
        }
        for (type in listOf(0x02L, 0x06L, 0x08L, 0x09L)) {
            row(
                wtId("§4.3", "the HTTP/2 frame type 0x${type.toString(16)} is reserved and is not skipped (RFC 9114 §7.2.8)"),
                violated(
                    Http3Violation.Placement.ReservedHttp2Frame(type),
                    Http3ErrorCode.FRAME_UNEXPECTED,
                    Http3Violation.Placement.ReservedHttp2Frame(type),
                ),
            ) {
                bytes(frame(type, listOf(1)))
            }
        }
        for (
        (name, type) in
        listOf(
            "HEADERS" to Http3FrameType.HEADERS,
            "CANCEL_PUSH" to Http3FrameType.CANCEL_PUSH,
            "SETTINGS" to Http3FrameType.SETTINGS,
            "PUSH_PROMISE" to Http3FrameType.PUSH_PROMISE,
            "GOAWAY" to Http3FrameType.GOAWAY,
            "MAX_PUSH_ID" to Http3FrameType.MAX_PUSH_ID,
            "WT_STREAM" to WebTransportWire.WT_BIDI_STREAM_SIGNAL,
        )
        ) {
            row(
                wtId(
                    "§4.3",
                    "a $name frame on an established session's CONNECT stream is a connection error of H3_FRAME_UNEXPECTED, and ends the session",
                ),
                violated(
                    unexpectedOnConnect(type),
                    Http3ErrorCode.FRAME_UNEXPECTED,
                    unexpectedOnConnect(type),
                ),
            ) {
                bytes(frame(type, listOf(0)))
            }
        }
    }
    return all.rows
}

/** The rule a frame of [type] breaks where it is. */
internal fun unexpectedOnConnect(type: Long): Http3Violation =
    if (type == WebTransportWire.WT_BIDI_STREAM_SIGNAL) {
        Http3Violation.WebTransportH3.WebTransportStreamSignalOutOfPlace
    } else {
        Http3Violation.Placement.UnexpectedFrame(type, Http3FrameContext.WEBTRANSPORT_CONNECT_STREAM)
    }

private fun connectionEnded(): ConnectVerdict {
    val end = QuicConnectionEnd.ByASide.ByPeerTransport(QuicError.NoError)
    return ConnectVerdict(SessionState.Ended(SessionOver.connectionEnded(end)).toString(), emptyList(), 0)
}

internal class WebTransportConnectStreamConformanceTest : ConformanceTable<ConnectVerdict>("webtransport-connect-stream") {
    override val workBudget get() = WorkBudget(base = 16, perByte = 3)

    // Two pooled buffers of the library's default size are the base: the one the stream lends a read in and the one a capsule is
    // held in. The capsule itself is held at most twice over, while it moves into the next piece's buffer.
    override val heldBudget get() = HeldBudget(base = 2L * 64 * 1024, perByte = 4)

    private val table = rows()

    override val cases: List<Case<ConnectVerdict>> =
        table.map { row ->
            Case(
                row.id,
                script {
                    for (event in row.events) {
                        when (event) {
                            is Event.Bytes -> peer(bufferOf(ByteArray(event.bytes.size) { event.bytes[it].toByte() }))
                            Event.Fin -> peerFinishes()
                            Event.ConnectionLost -> linkLost()
                        }
                    }
                },
                row.verdict,
            )
        }

    private val boundaries = table.mapNotNull { row -> row.readBoundary?.let { row.id to it } }.toMap()

    // A cut exactly at the end of the close capsule's frame hands the bytes after it to a later read, by which time the
    // session has ended by the peer's close and stopped reading: those rows say so on their own (the one with two steps).
    override fun splitsOf(case: Case<ConnectVerdict>): List<Split> {
        val boundary = boundaries[case.id] ?: return case.script.splits()
        return case.script.splits().filter { it != Split.ByteByByte && it != Split.At(boundary) }
    }

    override fun observe(
        case: Case<ConnectVerdict>,
        steps: List<Step>,
    ): ConnectVerdict {
        val scope = TestScope()
        val buffers = TrackingBuffers(HeldBuffers())
        val counted = CountedPool(buffers, BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 0, factory = buffers))
        val running = scope.runSession(counted = counted)
        scope.runCurrent()
        for (step in steps) {
            when (step) {
                is Step.Peer -> running.peer.send(step.bytes.drain())
                Step.PeerFinishes -> running.peer.fin()
                Step.LinkLost -> running.peer.connectionGone(QuicConnectionEnd.ByASide.ByPeerTransport(QuicError.NoError))
                is Step.Advance -> error("a CONNECT stream's rows run in no time")
            }
            scope.runCurrent()
        }
        val state = running.session.state()
        val escalated = if (running.table.escalated.isCompleted) running.table.escalated.getCompleted() else null
        val verdict =
            ConnectVerdict(
                state.toString(),
                running.peer.did.toList(),
                if (state is SessionState.Ended) running.counted.outstanding() else 0,
                escalated,
            )
        scope.cancel()
        running.counted.release()
        return verdict
    }

    private fun ReadBuffer.drain(): List<Int> = List(remaining()) { readByte().toInt() and 0xFF }
}
