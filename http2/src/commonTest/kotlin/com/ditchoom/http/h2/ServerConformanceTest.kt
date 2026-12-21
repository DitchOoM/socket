// Third-party notice: THIRD_PARTY_NOTICES/h2spec.md
package com.ditchoom.http.h2

import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Deviation
import com.ditchoom.sansio.testkit.conformance.H2SpecGroup
import com.ditchoom.sansio.testkit.conformance.Ledger
import com.ditchoom.sansio.testkit.conformance.LedgerSuite
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.ledger
import com.ditchoom.sansio.testkit.conformance.script
import kotlin.test.Test
import kotlin.test.assertEquals

/** The server reset one stream and went on: RST_STREAM([code]) on [stream], and what the handler saw. */
internal data class Reset(
    val stream: Int,
    val code: H2Code,
    val log: List<String> = emptyList(),
) : Outcome

/** The server carried on: what the handler saw, the statuses and DATA it wrote, its ACKs and PONGs, and whether it still answers a PING. */
internal data class Served(
    val log: List<String> = emptyList(),
    val answered: List<String> = emptyList(),
    val data: List<String> = emptyList(),
    val settingsAcks: Int = 0,
    val pings: List<String> = emptyList(),
    val alive: Boolean = true,
) : Outcome

private fun http(
    section: String,
    number: Int,
) = CaseId.H2Spec(H2SpecGroup.Http2, section, number)

private fun generic(
    section: String,
    number: Int,
    @Suppress("UNUSED_PARAMETER") unused: Unit = Unit,
) = CaseId.H2Spec(H2SpecGroup.Generic, section, number)

private fun hpack(
    section: String,
    number: Int,
) = CaseId.H2Spec(H2SpecGroup.Hpack, section, number)

/**
 * One row of the served table: the client's bytes, one step per element of [phases] (the server flushes between them, so a response
 * written for the first has gone out before the second arrives), and how the server must end it.
 */
internal class ServedRow(
    val id: CaseId,
    val phases: List<ByteArray>,
    val outcome: Outcome,
    val hello: ByteArray = clientHello,
    val settings: H2ServerSettings = H2ServerSettings.Default,
    val respond: Respond = Respond.Never,
) {
    constructor(
        id: CaseId,
        bytes: ByteArray,
        outcome: Outcome,
        hello: ByteArray = clientHello,
        settings: H2ServerSettings = H2ServerSettings.Default,
        respond: Respond = Respond.Never,
    ) : this(id, listOf(bytes), outcome, hello, settings, respond)
}

private val zeros8 = ByteArray(8)
private val pingAck0 = "0000000000000000"
private val priority5 = bytes(0, 0, 0, 0, 255)
private val authority = bytes(0x01, 1) + ascii("h")
private val reqGet = "request 1 GET /"
private val reqPost = "request 1 POST /"
private val end0 = "contentEnded 1 PeerFinished bytes=0"

private fun endOf(n: Int) = "contentEnded 1 PeerFinished bytes=$n"

private fun rawString(text: String): ByteArray = bytes(text.length) + ascii(text)

private val huffmanWww: ByteArray = bytes(0x8C, 0xF1, 0xE3, 0xC2, 0xE5, 0xF2, 0x3A, 0x6B, 0xA0, 0xAB, 0x90, 0xF4, 0xFF)
private val huffmanCustomKey: ByteArray = bytes(0x88, 0x25, 0xA8, 0x49, 0xE9, 0x5B, 0xA9, 0x7D, 0x7F)
private val huffmanCustomValue: ByteArray = bytes(0x89, 0x25, 0xA8, 0x49, 0xE9, 0x5B, 0xB8, 0xE8, 0xB4, 0xBF)

private fun conn(
    code: H2Code,
    rule: H2Violation,
) = Connection(code, rule)

private val idle = conn(H2Code.ProtocolError, H2Violation.Frame.IdleStream)
private val continuation = conn(H2Code.ProtocolError, H2Violation.Frame.ExpectedContinuation)
private val zeroStream = conn(H2Code.ProtocolError, H2Violation.Frame.WrongStreamZero)
private val malformedFields = Reset(1, H2Code.ProtocolError, emptyList())

private fun ping(payload: ByteArray = zeros8) = frame(PING, 0, 0, payload)

private fun rst(
    stream: Int,
    code: Long = 8,
) = frame(RST_STREAM, 0, stream, int32(code))

private fun get1(vararg extra: ByteArray) = get(1, END_STREAM, *extra)

/** A request the handler never sees, reset PROTOCOL_ERROR: the block [block] is not a request (RFC 9113 §8.1.1). */
private fun malformed(
    id: CaseId,
    vararg block: ByteArray,
) = ServedRow(id, headers(1, END_STREAM, *block), malformedFields)

private val servedPingProbe = Served(pings = listOf(pingAck0))

/** The rows of h2spec's server run (generic, http2, hpack: 147 cases) as our server answers them, plus the frame-level rows of the H2 table that need no stream. */
internal val servedRows: List<ServedRow> =
    listOf(
        // generic 1 / http2 3.5: the client's connection preface
        ServedRow(generic("1", 1), ByteArray(0), Ignored),
        ServedRow(http("3.5", 1), ByteArray(0), Ignored),
        ServedRow(
            http("3.5", 2),
            ByteArray(0),
            conn(H2Code.ProtocolError, H2Violation.Settings.PrefaceNotSettings),
            hello = ascii("INVALID CONNECTION PREFACE\r\n\r\n") + settings(),
        ),
        // 4.1: unknown type, undefined flags and the reserved bit are ignored, and the connection still works
        ServedRow(http("4.1", 1), frame(0x16, 0, 0, zeros8) + ping(), servedPingProbe),
        ServedRow(http("4.1", 2), frame(PING, 0x16, 0, zeros8), servedPingProbe),
        ServedRow(http("4.1", 3), bytes(0, 0, 8, PING, 0x16, 0x80, 0, 0, 0) + zeros8, servedPingProbe),
        // 4.2: 2^14 octets is accepted; a larger frame is a connection error
        ServedRow(
            http("4.2", 1),
            post(1) + frame(DATA, END_STREAM, 1, ByteArray(16_384)),
            Served(log = listOf(reqPost, endOf(16_384))),
        ),
        ServedRow(
            http("4.2", 2),
            post(1) + frame(DATA, END_STREAM, 1, ByteArray(16_385)),
            conn(H2Code.FrameSizeError, H2Violation.Frame.FrameTooLarge),
        ),
        ServedRow(
            http("4.2", 3),
            frame(HEADERS, END_STREAM or END_HEADERS, 1, ByteArray(16_385)),
            conn(H2Code.FrameSizeError, H2Violation.Frame.FrameTooLarge),
        ),
        // 4.3: a header block that does not decode fails the connection; a header block is contiguous
        ServedRow(
            http("4.3", 1),
            frame(HEADERS, END_STREAM or END_HEADERS, 1, bytes(0x40)),
            conn(H2Code.CompressionError, H2Violation.Hpack.Truncated),
        ),
        ServedRow(http("4.3", 2), frame(HEADERS, 0, 1, getBlock) + frame(PRIORITY, 0, 1, priority5), continuation),
        ServedRow(http("4.3", 3), frame(HEADERS, 0, 1, getBlock) + get(3), continuation),
        // 5.1: idle
        ServedRow(http("5.1", 1), frame(DATA, 0, 1, ascii("test")), idle),
        ServedRow(http("5.1", 2), rst(1), idle),
        ServedRow(http("5.1", 3), frame(WINDOW_UPDATE, 0, 1, int32(100)), idle),
        ServedRow(http("5.1", 4), frame(CONTINUATION, END_HEADERS, 1, ByteArray(0)), continuation),
        // 5.1: half-closed (remote): the request ended, the answer is not given
        ServedRow(
            http("5.1", 5),
            get(1) + data(1, "test", END_STREAM),
            Reset(1, H2Code.StreamClosed, listOf(reqGet, end0, "ended 1 Violated:Http2/Frame/StreamClosed")),
        ),
        ServedRow(
            http("5.1", 6),
            get(1) + get(1),
            Reset(1, H2Code.StreamClosed, listOf(reqGet, end0, "ended 1 Violated:Http2/Frame/StreamClosed")),
        ),
        ServedRow(http("5.1", 7), get(1) + frame(CONTINUATION, END_HEADERS, 1, ByteArray(0)), continuation),
        // 5.1: closed by the client's own reset
        ServedRow(
            http("5.1", 8),
            post(1) + rst(1) + data(1, "test", END_STREAM),
            Reset(1, H2Code.StreamClosed, listOf(reqPost, "contentEnded 1 PeerReset:CANCEL(0x8)", "ended 1 PeerReset:CANCEL(0x8)")),
        ),
        ServedRow(
            http("5.1", 9),
            post(1) + rst(1) + get(1),
            Reset(1, H2Code.StreamClosed, listOf(reqPost, "contentEnded 1 PeerReset:CANCEL(0x8)", "ended 1 PeerReset:CANCEL(0x8)")),
        ),
        ServedRow(http("5.1", 10), post(1) + rst(1) + frame(CONTINUATION, END_HEADERS, 1, ByteArray(0)), continuation),
        // 5.1: closed, both sides ended (the answer went out between the two steps)
        ServedRow(
            http("5.1", 11),
            listOf(get(1), data(1, "test", END_STREAM)),
            conn(H2Code.StreamClosed, H2Violation.Frame.StreamClosed),
            respond = Respond.Empty,
        ),
        ServedRow(
            http("5.1", 12),
            listOf(get(1), get(1)),
            conn(H2Code.StreamClosed, H2Violation.Frame.StreamClosed),
            respond = Respond.Empty,
        ),
        ServedRow(
            http("5.1", 13),
            listOf(get(1), frame(CONTINUATION, END_HEADERS, 1, ByteArray(0))),
            continuation,
            respond = Respond.Empty,
        ),
        // 5.1.1: ids are odd and rise
        ServedRow(http("5.1.1", 1), get(2), idle),
        ServedRow(
            http("5.1.1", 2),
            listOf(get(5), get(3)),
            conn(H2Code.ProtocolError, H2Violation.Frame.StreamIdOrder),
            respond = Respond.Empty,
        ),
        // 5.1.2: a stream past MAX_CONCURRENT_STREAMS is refused, and nothing else is lost
        ServedRow(
            http("5.1.2", 1),
            post(1) + post(3),
            Reset(3, H2Code.RefusedStream, listOf("request 1 POST /")),
            settings = H2ServerSettings.Default.withMaxConcurrentStreams(1),
        ),
        // 5.3.1: RFC 9113 §5.3.2 retired the priority tree; a stream that depends on itself is not an error here
        ServedRow(
            http("5.3.1", 1),
            frame(HEADERS, END_STREAM or END_HEADERS or PRIORITY_FLAG, 1, int32(1) + bytes(255) + getBlock),
            Served(log = listOf(reqGet, end0)),
        ),
        ServedRow(http("5.3.1", 2), frame(PRIORITY, 0, 1, int32(1) + bytes(255)), Ignored),
        // 5.4.1: an invalid PING (on a stream) fails the connection with a GOAWAY
        ServedRow(http("5.4.1", 1), frame(PING, 0, 3, zeros8), zeroStream),
        ServedRow(http("5.4.1", 2), frame(PING, 0, 3, zeros8), zeroStream),
        // 5.5: unknown frames are ignored, but not inside a header block
        ServedRow(http("5.5", 1), frame(0xFF, 0, 0, zeros8) + ping(), servedPingProbe),
        ServedRow(http("5.5", 2), frame(HEADERS, 0, 1, getBlock) + frame(0x16, 0, 1, zeros8), continuation),
        // 6.1: DATA
        ServedRow(http("6.1", 1), frame(DATA, 0, 0, ascii("x")), zeroStream),
        ServedRow(
            http("6.1", 2),
            get(1) + data(1, "test", END_STREAM),
            Reset(1, H2Code.StreamClosed, listOf(reqGet, end0, "ended 1 Violated:Http2/Frame/StreamClosed")),
        ),
        ServedRow(
            http("6.1", 3),
            post(1) + frame(DATA, PADDED, 1, bytes(3) + ascii("ab")),
            conn(H2Code.ProtocolError, H2Violation.Frame.PaddingTooLong),
        ),
        // 6.2: HEADERS
        ServedRow(
            http("6.2", 1),
            frame(HEADERS, 0, 1, getBlock) + frame(PRIORITY, 0, 1, priority5) + frame(CONTINUATION, END_HEADERS, 1, ByteArray(0)),
            continuation,
        ),
        ServedRow(http("6.2", 2), frame(HEADERS, 0, 1, getBlock) + get(3), continuation),
        ServedRow(http("6.2", 3), headers(0, END_STREAM, getBlock), zeroStream),
        ServedRow(
            http("6.2", 4),
            frame(HEADERS, PADDED or END_HEADERS, 1, bytes(9) + getBlock),
            conn(H2Code.ProtocolError, H2Violation.Frame.PaddingTooLong),
        ),
        // 6.3: PRIORITY
        ServedRow(http("6.3", 1), frame(PRIORITY, 0, 0, priority5), zeroStream),
        ServedRow(http("6.3", 2), frame(PRIORITY, 0, 1, bytes(0, 0, 0)), conn(H2Code.FrameSizeError, H2Violation.Frame.FrameSizeForType)),
        // 6.4: RST_STREAM
        ServedRow(http("6.4", 1), frame(RST_STREAM, 0, 0, int32(0)), zeroStream),
        ServedRow(http("6.4", 2), rst(5, 0), idle),
        ServedRow(http("6.4", 3), frame(RST_STREAM, 0, 1, bytes(0, 0, 0)), conn(H2Code.FrameSizeError, H2Violation.Frame.FrameSizeForType)),
        // 6.5: SETTINGS
        ServedRow(
            http("6.5", 1),
            frame(SETTINGS, ACK, 0, ByteArray(6)),
            conn(H2Code.FrameSizeError, H2Violation.Settings.SettingsAckWithPayload),
        ),
        ServedRow(http("6.5", 2), frame(SETTINGS, 0, 1, ByteArray(0)), zeroStream),
        ServedRow(http("6.5", 3), frame(SETTINGS, 0, 0, ByteArray(5)), conn(H2Code.FrameSizeError, H2Violation.Frame.FrameSizeForType)),
        ServedRow(http("6.5.2", 1), settings(0x2 to 2L), conn(H2Code.ProtocolError, H2Violation.Settings.SettingValue)),
        ServedRow(http("6.5.2", 2), settings(0x4 to 2147483648L), conn(H2Code.FlowControlError, H2Violation.Flow.WindowOverflow)),
        ServedRow(http("6.5.2", 3), settings(0x5 to 16_383L), conn(H2Code.ProtocolError, H2Violation.Settings.SettingValue)),
        ServedRow(http("6.5.2", 4), settings(0x5 to 16_777_216L), conn(H2Code.ProtocolError, H2Violation.Settings.SettingValue)),
        ServedRow(http("6.5.2", 5), settings(0xFF to 1L), Served(settingsAcks = 1)),
        ServedRow(
            http("6.5.3", 1),
            listOf(settings(0x4 to 2L, 0x4 to 5L), get(1), frame(WINDOW_UPDATE, 0, 1, int32(100))),
            Served(
                log = listOf(reqGet, end0, "ended 1 WeFinished"),
                answered = listOf("1:200"),
                data = listOf("01234", "56789", ""),
                settingsAcks = 1,
            ),
            respond = Respond.With("0123456789"),
        ),
        ServedRow(http("6.5.3", 2), settings(0x3 to 100L), Served(settingsAcks = 1)),
        // 6.7: PING is answered with its payload; a PING ACK is not answered
        ServedRow(http("6.7", 1), frame(PING, 0, 0, bytes(1, 2, 3, 4, 5, 6, 7, 8)), Served(pings = listOf("0102030405060708"))),
        ServedRow(
            http("6.7", 2),
            frame(PING, ACK, 0, bytes(9, 9, 9, 9, 9, 9, 9, 9)) + frame(PING, 0, 0, bytes(1, 2, 3, 4, 5, 6, 7, 8)),
            Served(pings = listOf("0102030405060708")),
        ),
        ServedRow(http("6.7", 3), frame(PING, 0, 3, zeros8), zeroStream),
        ServedRow(
            http("6.7", 4),
            frame(PING, 0, 0, bytes(1, 2, 3, 4, 5, 6, 7)),
            conn(H2Code.FrameSizeError, H2Violation.Frame.FrameSizeForType),
        ),
        ServedRow(http("6.8", 1), frame(GOAWAY, 0, 3, int32(0) + int32(0)), zeroStream),
        // 6.9: WINDOW_UPDATE
        ServedRow(http("6.9", 1), frame(WINDOW_UPDATE, 0, 0, int32(0)), conn(H2Code.ProtocolError, H2Violation.Flow.ZeroWindowIncrement)),
        ServedRow(
            http("6.9", 2),
            post(1) + frame(WINDOW_UPDATE, 0, 1, int32(0)),
            Reset(
                1,
                H2Code.ProtocolError,
                listOf(
                    reqPost,
                    "contentEnded 1 Violated:Http2/Flow/ZeroWindowIncrement",
                    "ended 1 Violated:Http2/Flow/ZeroWindowIncrement",
                ),
            ),
        ),
        ServedRow(
            http("6.9", 3),
            frame(WINDOW_UPDATE, 0, 0, bytes(0, 0, 1)),
            conn(H2Code.FrameSizeError, H2Violation.Frame.FrameSizeForType),
        ),
        // 6.9.1: windows
        ServedRow(
            http("6.9.1", 1),
            listOf(settings(0x4 to 1L), get(1), frame(WINDOW_UPDATE, 0, 1, int32(100))),
            Served(
                log = listOf(reqGet, end0, "ended 1 WeFinished"),
                answered = listOf("1:200"),
                data = listOf("0", "123456789", ""),
                settingsAcks = 1,
            ),
            respond = Respond.With("0123456789"),
        ),
        ServedRow(
            http("6.9.1", 2),
            frame(WINDOW_UPDATE, 0, 0, int32(2147483647)) + frame(WINDOW_UPDATE, 0, 0, int32(2147483647)),
            conn(H2Code.FlowControlError, H2Violation.Flow.WindowOverflow),
        ),
        ServedRow(
            http("6.9.1", 3),
            post(1) + frame(WINDOW_UPDATE, 0, 1, int32(2147483647)) + frame(WINDOW_UPDATE, 0, 1, int32(2147483647)),
            Reset(
                1,
                H2Code.FlowControlError,
                listOf(reqPost, "contentEnded 1 Violated:Http2/Flow/WindowOverflow", "ended 1 Violated:Http2/Flow/WindowOverflow"),
            ),
        ),
        // 6.9.2: INITIAL_WINDOW_SIZE changed with a response in flight moves its window by the difference
        ServedRow(
            http("6.9.2", 1),
            listOf(settings(0x4 to 4L), get(1), settings(0x4 to 8L)),
            Served(log = listOf(reqGet, end0), answered = listOf("1:200"), data = listOf("0123", "4567"), settingsAcks = 2),
            respond = Respond.With("0123456789"),
        ),
        ServedRow(
            http("6.9.2", 2),
            listOf(
                settings(0x4 to 4L),
                get(1),
                settings(0x4 to 2L),
                frame(WINDOW_UPDATE, 0, 1, int32(2)),
                frame(WINDOW_UPDATE, 0, 1, int32(3)),
            ),
            Served(log = listOf(reqGet, end0), answered = listOf("1:200"), data = listOf("0123", "456"), settingsAcks = 2),
            respond = Respond.With("0123456789"),
        ),
        ServedRow(http("6.9.2", 3), settings(0x4 to 2147483648L), conn(H2Code.FlowControlError, H2Violation.Flow.WindowOverflow)),
        // 6.10: CONTINUATION
        ServedRow(
            http("6.10", 1),
            frame(HEADERS, END_STREAM, 1, getBlock) + frame(CONTINUATION, 0, 1, literal("x", "1")) +
                frame(CONTINUATION, END_HEADERS, 1, literal("y", "2")) + ping(),
            Served(log = listOf(reqGet, end0), pings = listOf(pingAck0)),
        ),
        ServedRow(
            http("6.10", 2),
            frame(HEADERS, 0, 1, getBlock) + frame(CONTINUATION, 0, 1, literal("x", "1")) + data(1, "test", END_STREAM),
            continuation,
        ),
        ServedRow(
            http("6.10", 3),
            frame(HEADERS, END_STREAM, 1, getBlock) + frame(CONTINUATION, END_HEADERS, 0, literal("x", "1")),
            continuation,
        ),
        ServedRow(http("6.10", 4), get(1, END_STREAM) + frame(CONTINUATION, END_HEADERS, 1, literal("x", "1")), continuation),
        ServedRow(
            http("6.10", 5),
            frame(HEADERS, END_STREAM, 1, getBlock) + frame(CONTINUATION, END_HEADERS, 1, literal("x", "1")) +
                frame(CONTINUATION, END_HEADERS, 1, literal("y", "2")),
            continuation,
        ),
        ServedRow(
            http("6.10", 6),
            frame(HEADERS, 0, 1, getBlock) + data(1, "test") + frame(CONTINUATION, 0, 1, literal("x", "1")) +
                frame(CONTINUATION, END_HEADERS, 0, literal("y", "2")),
            continuation,
        ),
        // 7: unknown error codes are read as themselves
        ServedRow(http("7", 1), frame(GOAWAY, 0, 0, int32(0) + int32(0xFF)) + ping(), servedPingProbe),
        ServedRow(
            http("7", 2),
            post(1) + frame(RST_STREAM, 0, 1, int32(0xFF)),
            Served(log = listOf(reqPost, "contentEnded 1 PeerReset:UNKNOWN(0xff)", "ended 1 PeerReset:UNKNOWN(0xff)")),
        ),
        // 8.1: a second HEADERS that does not end the request
        ServedRow(
            http("8.1", 1),
            post(1) + headers(1, 0, literal("x", "1")),
            Reset(
                1,
                H2Code.ProtocolError,
                listOf(
                    reqPost,
                    "contentEnded 1 Violated:Http2/Message/UnexpectedHeaders",
                    "ended 1 Violated:Http2/Message/UnexpectedHeaders",
                ),
            ),
        ),
        // 8.1.2: a request is malformed (reset, no handler) by its fields
        malformed(http("8.1.2", 1), getBlock, literal("X-Upper", "1")),
        malformed(http("8.1.2.1", 1), getBlock, literal(":foo", "1")),
        malformed(http("8.1.2.1", 2), getBlock, bytes(0x88)),
        ServedRow(
            http("8.1.2.1", 3),
            post(1) + headers(1, END_STREAM, literal(":method", "GET")),
            Reset(
                1,
                H2Code.ProtocolError,
                listOf(reqPost, "contentEnded 1 Violated:Http2/Message/MalformedFields", "ended 1 Violated:Http2/Message/MalformedFields"),
            ),
        ),
        malformed(http("8.1.2.1", 4), bytes(0x82, 0x86), literal("x", "1"), bytes(0x84), authority),
        malformed(http("8.1.2.2", 1), getBlock, literal("connection", "keep-alive")),
        malformed(http("8.1.2.2", 2), getBlock, literal("te", "trailers, deflate")),
        malformed(http("8.1.2.3", 1), bytes(0x82, 0x86), bytes(0x04, 0), authority),
        malformed(http("8.1.2.3", 2), bytes(0x86, 0x84), authority),
        malformed(http("8.1.2.3", 3), bytes(0x82, 0x84), authority),
        malformed(http("8.1.2.3", 4), bytes(0x82, 0x86), authority),
        malformed(http("8.1.2.3", 5), bytes(0x82, 0x82, 0x86, 0x84), authority),
        malformed(http("8.1.2.3", 6), bytes(0x82, 0x86, 0x86, 0x84), authority),
        malformed(http("8.1.2.3", 7), bytes(0x82, 0x86, 0x84, 0x84), authority),
        ServedRow(
            http("8.1.2.6", 1),
            post(1, 0, literal("content-length", "1")) + data(1, "123456789", END_STREAM),
            Reset(
                1,
                H2Code.ProtocolError,
                listOf(reqPost, "contentEnded 1 Violated:Http2/Message/ContentLength", "ended 1 Violated:Http2/Message/ContentLength"),
            ),
        ),
        ServedRow(
            http("8.1.2.6", 2),
            post(1, 0, literal("content-length", "4")) + data(1, "12") + data(1, "345", END_STREAM),
            Reset(
                1,
                H2Code.ProtocolError,
                listOf(reqPost, "contentEnded 1 Violated:Http2/Message/ContentLength", "ended 1 Violated:Http2/Message/ContentLength"),
            ),
        ),
        // 8.2: a client never pushes
        ServedRow(
            http("8.2", 1),
            frame(PUSH_PROMISE, END_HEADERS, 1, int32(2) + getBlock),
            conn(H2Code.ProtocolError, H2Violation.Frame.PushDisabled),
        ),
        // hpack
        ServedRow(hpack("2.3.3", 1), headers(1, END_STREAM, getBlock, bytes(0xBE)), conn(H2Code.CompressionError, H2Violation.Hpack.Index)),
        ServedRow(
            hpack("2.3.3", 2),
            headers(1, END_STREAM, getBlock, bytes(0x7F, 0x89, 0x01, 0x01, 0x78)),
            conn(H2Code.CompressionError, H2Violation.Hpack.Index),
        ),
        ServedRow(
            hpack("4.2", 1),
            headers(1, END_STREAM, getBlock, bytes(0x3F, 0xE1, 0x1F)),
            conn(H2Code.CompressionError, H2Violation.Hpack.TableSize),
        ),
        ServedRow(
            hpack("5.2", 1),
            headers(1, END_STREAM, getBlock, bytes(0x00, 0x82, 0x1F, 0xFF, 0x00)),
            conn(H2Code.CompressionError, H2Violation.Hpack.Huffman),
        ),
        ServedRow(
            hpack("5.2", 2),
            headers(1, END_STREAM, getBlock, bytes(0x00, 0x81, 0x00, 0x00)),
            conn(H2Code.CompressionError, H2Violation.Hpack.Huffman),
        ),
        ServedRow(
            hpack("5.2", 3),
            headers(1, END_STREAM, getBlock, bytes(0x00, 0x84, 0xFF, 0xFF, 0xFF, 0xFF)),
            conn(H2Code.CompressionError, H2Violation.Hpack.Huffman),
        ),
        ServedRow(hpack("6.1", 1), headers(1, END_STREAM, getBlock, bytes(0x80)), conn(H2Code.CompressionError, H2Violation.Hpack.Index)),
        ServedRow(
            hpack("6.3", 1),
            headers(1, END_STREAM, bytes(0x3F, 0xE2, 0x1F) + getBlock),
            conn(H2Code.CompressionError, H2Violation.Hpack.TableSize),
        ),
        // generic 2: frames on a stream the request has finished
        ServedRow(generic("2", 1), frame(PRIORITY, 0, 5, priority5), Ignored),
        ServedRow(generic("2", 2), get(1) + frame(WINDOW_UPDATE, 0, 1, int32(100)), Served(log = listOf(reqGet, end0))),
        ServedRow(generic("2", 3), get(1) + frame(PRIORITY, 0, 1, priority5), Served(log = listOf(reqGet, end0))),
        ServedRow(
            generic("2", 4),
            get(1) + rst(1),
            Served(log = listOf(reqGet, end0, "ended 1 PeerReset:CANCEL(0x8)")),
        ),
        ServedRow(
            generic("2", 5),
            get(1) + rst(1) + frame(PRIORITY, 0, 1, priority5),
            Served(log = listOf(reqGet, end0, "ended 1 PeerReset:CANCEL(0x8)")),
        ),
        // generic 3: every kind of valid frame a client sends
        ServedRow(generic("3.1", 1), post(1) + data(1, "test", END_STREAM), Served(log = listOf(reqPost, endOf(4)))),
        ServedRow(generic("3.1", 2), post(1) + data(1, "test") + data(1, "test", END_STREAM), Served(log = listOf(reqPost, endOf(8)))),
        ServedRow(
            generic("3.1", 3),
            post(1) + frame(DATA, PADDED or END_STREAM, 1, bytes(5) + ascii("test") + ByteArray(5)),
            Served(log = listOf(reqPost, endOf(4))),
        ),
        ServedRow(generic("3.2", 1), get(1), Served(log = listOf(reqGet, end0))),
        ServedRow(
            generic("3.2", 2),
            frame(HEADERS, PADDED or END_HEADERS or END_STREAM, 1, bytes(5) + getBlock + ByteArray(5)),
            Served(log = listOf(reqGet, end0)),
        ),
        ServedRow(
            generic("3.2", 3),
            frame(HEADERS, PRIORITY_FLAG or END_HEADERS or END_STREAM, 1, int32(0) + bytes(255) + getBlock),
            Served(log = listOf(reqGet, end0)),
        ),
        ServedRow(generic("3.3", 1), frame(PRIORITY, 0, 1, bytes(0, 0, 0, 0, 0)), Ignored),
        ServedRow(generic("3.3", 2), frame(PRIORITY, 0, 1, bytes(0, 0, 0, 0, 255)), Ignored),
        ServedRow(generic("3.3", 3), frame(PRIORITY, 0, 1, int32(3) + bytes(10)), Ignored),
        ServedRow(generic("3.3", 4), frame(PRIORITY, 0, 1, int32(0x8000_0003L) + bytes(10)), Ignored),
        ServedRow(generic("3.3", 5), frame(PRIORITY, 0, 5, priority5) + get(1), Served(log = listOf(reqGet, end0))),
        ServedRow(
            generic("3.4", 1),
            post(1) + rst(1),
            Served(log = listOf(reqPost, "contentEnded 1 PeerReset:CANCEL(0x8)", "ended 1 PeerReset:CANCEL(0x8)")),
        ),
        ServedRow(generic("3.5", 1), settings(), Served(settingsAcks = 1)),
        ServedRow(generic("3.7", 1), ping(), servedPingProbe),
        ServedRow(generic("3.8", 1), frame(GOAWAY, 0, 0, int32(1) + int32(0)) + ping(), servedPingProbe),
        ServedRow(generic("3.9", 1), frame(WINDOW_UPDATE, 0, 0, int32(100)), Ignored),
        ServedRow(generic("3.9", 2), post(1) + frame(WINDOW_UPDATE, 0, 1, int32(100)), Served(log = listOf(reqPost))),
        ServedRow(
            generic("3.10", 1),
            frame(HEADERS, END_STREAM, 1, getBlock) + frame(CONTINUATION, END_HEADERS, 1, literal("x", "1")),
            Served(log = listOf(reqGet, end0)),
        ),
        ServedRow(
            generic("3.10", 2),
            frame(HEADERS, END_STREAM, 1, getBlock) + frame(CONTINUATION, 0, 1, literal("x", "1")) +
                frame(CONTINUATION, END_HEADERS, 1, literal("y", "2")),
            Served(log = listOf(reqGet, end0)),
        ),
        // generic 4: whole exchanges, by method
        ServedRow(
            generic("4", 1),
            get(1),
            Served(log = listOf(reqGet, end0, "ended 1 WeFinished"), answered = listOf("1:200"), data = listOf("ok", "")),
            respond = Respond.With("ok"),
        ),
        ServedRow(
            generic("4", 2),
            headers(1, END_STREAM, method("HEAD"), bytes(0x86, 0x84), authority),
            Served(log = listOf("request 1 HEAD /", end0, "ended 1 WeFinished"), answered = listOf("1:200")),
            respond = Respond.With("ok"),
        ),
        ServedRow(
            generic("4", 3),
            post(1) + data(1, "ok", END_STREAM),
            Served(log = listOf(reqPost, endOf(2), "ended 1 WeFinished"), answered = listOf("1:200"), data = listOf("ok", "")),
            respond = Respond.AtEnd("ok"),
        ),
        ServedRow(
            generic("4", 4),
            post(1) + data(1, "ok") + headers(1, END_STREAM, literal("x", "1")),
            Served(
                log = listOf(reqPost, endOf(2).replace("bytes=2", "bytes=2 trailers=[x=1]"), "ended 1 WeFinished"),
                answered = listOf("1:200"),
                data = listOf("ok", ""),
            ),
            respond = Respond.AtEnd("ok"),
        ),
        // generic 5: every representation of RFC 7541 §6, in a request (Huffman strings are RFC 7541 appendix C.4.3's)
        ServedRow(generic("5", 1), headers(1, END_STREAM, getBlock, bytes(0x90)), Served(log = listOf(reqGet, end0))),
        ServedRow(generic("5", 2), headers(1, END_STREAM, getBlock, bytes(0x76, 3) + ascii("abc")), Served(log = listOf(reqGet, end0))),
        ServedRow(generic("5", 3), headers(1, END_STREAM, getBlock, bytes(0x76) + huffmanWww), Served(log = listOf(reqGet, end0))),
        ServedRow(
            generic("5", 4),
            headers(1, END_STREAM, getBlock, bytes(0x40) + rawString("x-k") + rawString("v")),
            Served(log = listOf(reqGet, end0)),
        ),
        ServedRow(
            generic("5", 5),
            headers(1, END_STREAM, getBlock, bytes(0x40) + huffmanCustomKey + huffmanCustomValue),
            Served(log = listOf(reqGet, end0)),
        ),
        ServedRow(
            generic("5", 6),
            headers(1, END_STREAM, getBlock, bytes(0x0F, 0x27, 3) + ascii("abc")),
            Served(log = listOf(reqGet, end0)),
        ),
        ServedRow(generic("5", 7), headers(1, END_STREAM, getBlock, bytes(0x0F, 0x27) + huffmanWww), Served(log = listOf(reqGet, end0))),
        ServedRow(
            generic("5", 8),
            headers(1, END_STREAM, getBlock, bytes(0x00) + rawString("x-k") + rawString("v")),
            Served(log = listOf(reqGet, end0)),
        ),
        ServedRow(
            generic("5", 9),
            headers(1, END_STREAM, getBlock, bytes(0x00) + huffmanCustomKey + huffmanCustomValue),
            Served(log = listOf(reqGet, end0)),
        ),
        ServedRow(
            generic("5", 10),
            headers(1, END_STREAM, getBlock, bytes(0x1F, 0x27, 3) + ascii("abc")),
            Served(log = listOf(reqGet, end0)),
        ),
        ServedRow(generic("5", 11), headers(1, END_STREAM, getBlock, bytes(0x1F, 0x27) + huffmanWww), Served(log = listOf(reqGet, end0))),
        ServedRow(
            generic("5", 12),
            headers(1, END_STREAM, getBlock, bytes(0x10) + rawString("x-k") + rawString("v")),
            Served(log = listOf(reqGet, end0)),
        ),
        ServedRow(
            generic("5", 13),
            headers(1, END_STREAM, getBlock, bytes(0x10) + huffmanCustomKey + huffmanCustomValue),
            Served(log = listOf(reqGet, end0)),
        ),
        ServedRow(generic("5", 14), headers(1, END_STREAM, bytes(0x3F, 0xE1, 0x1F) + getBlock), Served(log = listOf(reqGet, end0))),
        ServedRow(generic("5", 15), headers(1, END_STREAM, bytes(0x20, 0x3F, 0xE1, 0x1F) + getBlock), Served(log = listOf(reqGet, end0))),
    )

/**
 * The rows of the H2 table that are about the bytes, not about a client's stream 1: a frame's size, its stream, a setting, a header
 * block's HPACK. The same rule is read from the other end of the connection, so the same bytes earn the same verdict.
 */
private val reusedLabels =
    setOf(
        "4.2 frame above MAX_FRAME_SIZE",
        "4.1 unknown frame type ignored",
        "6.1 DATA on stream 0",
        "6.1 DATA padding too long",
        "5.1 DATA on an idle stream",
        "6.2 HEADERS on stream 0",
        "5.1.1 HEADERS on an even (server) stream",
        "6.2 HEADERS padding too long",
        "6.3 PRIORITY ignored",
        "6.3 PRIORITY on stream 0",
        "6.4 RST_STREAM on stream 0",
        "6.4 RST_STREAM of the wrong size",
        "6.4 RST_STREAM on an idle stream",
        "6.5 SETTINGS not a multiple of 6",
        "6.5 SETTINGS on a stream",
        "6.5 SETTINGS ACK with a payload",
        "6.5.2 MAX_FRAME_SIZE below 2^14",
        "6.5.2 MAX_FRAME_SIZE above 2^24-1",
        "6.5.2 INITIAL_WINDOW_SIZE above 2^31-1",
        "8.4 PUSH_PROMISE with push disabled",
        "6.7 PING of the wrong size",
        "6.7 PING on a stream",
        "6.8 GOAWAY on a stream",
        "6.8 GOAWAY too short",
        "6.9 WINDOW_UPDATE of 0 on the connection",
        "6.9.1 connection window past 2^31-1",
        "6.9 WINDOW_UPDATE of the wrong size",
        "6.10 CONTINUATION without a HEADERS",
        "6.10 another frame inside a header block",
        "6.10 CONTINUATION of another stream",
        "7541 2.3.3 index 0",
        "7541 2.3.3 index past both tables",
        "7541 5.1 an integer cut short",
        "7541 5.1 an integer too large",
        "7541 5.2 a string past the block",
        "7541 5.2 Huffman padding not all ones",
        "7541 5.2 Huffman padding past 7 bits",
        "7541 5.2 EOS inside a Huffman string",
        "7541 4.2 table size above the setting",
        "7541 4.2 table size update after a field",
    )

/** What a role-neutral row of the H2 table says, as a row of this table. */
internal fun reusedRows(rows: List<Row>): List<ServedRow> =
    rows.filter { it.label in reusedLabels }.map { ServedRow(it.id, it.bytes, it.outcome) }

/**
 * The server role against every case of h2spec's server run and every frame-level rule the client table has, each at every split of
 * its bytes: the verdict is what a client sees the server write (a GOAWAY and its code, a RST_STREAM and its code) and what the
 * handler saw. A row that expects [Connection] also holds the violation the server named.
 */
internal class ServerConformanceTest : ConformanceTable<Outcome>("h2-served") {
    override val workBudget get() = WorkBudget(base = 96, perByte = 60)

    internal val rows: List<ServedRow> = servedRows + reusedRows(ConformanceTest().rows)

    override val cases: List<Case<Outcome>> =
        rows.map { row -> Case(row.id, script { for (p in row.phases) peer(buffer(p)) }, row.outcome) }

    private val byId = rows.associateBy { it.id }

    override fun observe(
        case: Case<Outcome>,
        steps: List<Step>,
    ): Outcome {
        val row = byId.getValue(case.id)
        val rig = ServerRig(settings = row.settings, hello = row.hello, respond = row.respond)
        // our preface and the ACK of the client's SETTINGS are not what a row is about; a GOAWAY on the hello is
        val frames = ArrayList(rig.frames().filter { it.type != SETTINGS })
        for (step in steps) {
            if (step is Step.Peer && !rig.h.isEnded && !rig.h.hasRefused) {
                rig.feed(step.bytes)
                frames.addAll(rig.frames())
            }
        }
        return classify(rig, frames)
    }

    private fun classify(
        rig: ServerRig,
        frames: List<Frame>,
    ): Outcome {
        val goAway = frames.firstOrNull { it.type == GOAWAY }
        if (goAway == null && rig.h.isEnded) {
            // RFC 9113 §3.4: a connection that never began is closed, a GOAWAY is not owed.
            val failure = rig.server.verdict(End.Lost(LossKind.Other))
            val rule = failure as? H2Violation ?: return Odd("ended $failure")
            return Connection(rule.code, rule)
        }
        if (goAway != null) {
            val code = H2Code.decode(goAway.int(4))
            val failure = rig.server.verdict(End.Lost(LossKind.Other))
            val rule = failure as? H2Violation ?: return Odd("GOAWAY $code, the connection ended $failure")
            return Connection(code, rule)
        }
        val reset = frames.firstOrNull { it.type == RST_STREAM }
        if (reset != null) return Reset(reset.stream, H2Code.decode(reset.int(0)), rig.log.toList())
        val acks = frames.count { it.type == SETTINGS && it.flags and ACK != 0 }
        val pings = frames.filter { it.type == PING && it.flags and ACK != 0 }.map { it.payload.toHex() }
        val answered =
            rig.heads(frames).filter { it.second.any { f -> f.first == ":status" } }.map { (s, f) ->
                "$s:" +
                    f.first { it.first == ":status" }.second
            }
        val data = frames.filter { it.type == DATA }.map { it.payload.decodeToString() }
        val probe = ByteArray(8) { 0x70 }
        if (!rig.h.isEnded) rig.feed(frame(PING, 0, 0, probe))
        val alive = rig.frames().any { it.type == PING && it.flags and ACK != 0 && it.payload.contentEquals(probe) }
        val served = Served(rig.log.toList(), answered, data, acks, pings, alive)
        return if (alive && served == Served()) Ignored else served
    }

    @Test
    fun everyRowIsConsistentWithItsOwnRule() {
        for (row in rows) {
            when (val o = row.outcome) {
                is Connection -> assertEquals(o.code, o.rule.code, row.id.source)
                else -> Unit
            }
        }
    }
}

private fun ByteArray.toHex(): String = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

/**
 * h2spec's server run (generic, http2, hpack: 147 cases) against this server: every case a row of the served table with h2spec's own
 * id, bytes and answer, each green, two of them a fingerprinted deviation (RFC 9113 §5.3 retired the priority tree).
 */
internal class H2SpecServedLedgerTest : LedgerSuite() {
    override val tables: List<ConformanceTable<*>> = listOf(ServerConformanceTest())

    private fun selfDependence(observed: Outcome) =
        Deviation(
            rfc = "RFC 7540 section 5.3.1 (obsoleted by RFC 9113 section 5.3.2: the priority tree is deprecated)",
            required = "a stream error PROTOCOL_ERROR on the stream that depends on itself",
            observed = observed.toString(),
        )

    override val ledger: Ledger =
        ledger("h2spec-served", h2specServerPinned) {
            for (id in h2specServerPinned) {
                val case = id as CaseId.H2Spec
                if (case.group == H2SpecGroup.Http2 && case.section == "5.3.1") {
                    deviates("h2-served", case, selfDependence(servedRows.first { it.id == case }.outcome))
                } else {
                    inProcess("h2-served", case)
                }
            }
        }
}
