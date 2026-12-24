// Third-party notice: THIRD_PARTY_NOTICES/h2spec.md
package com.ditchoom.http.h2

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.h2.testkit.H2SpecFixtures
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

private val pingAck0 = "0000000000000000"
private val reqGet = "request 1 GET /"
private val reqPost = "request 1 POST /"
private val end0 = "contentEnded 1 PeerFinished bytes=0"

private fun endOf(n: Int) = "contentEnded 1 PeerFinished bytes=$n"

private fun conn(
    code: H2Code,
    rule: H2Violation,
) = Connection(code, rule)

private val idle = conn(H2Code.ProtocolError, H2Violation.Frame.IdleStream)
private val continuation = conn(H2Code.ProtocolError, H2Violation.Frame.ExpectedContinuation)
private val zeroStream = conn(H2Code.ProtocolError, H2Violation.Frame.WrongStreamZero)
private val malformedFields = Reset(1, H2Code.ProtocolError, emptyList())

/**
 * The row of h2spec's own case [id]: the bytes are what the real h2spec sent, recorded in `:http2-testkit` (the main connection of the
 * case: the last one, where a case first makes a probe connection), so no byte of the row is copied by hand. What this table keeps is
 * the reaction: [outcome], the server's settings and what its handler answers.
 */
internal fun served(
    id: CaseId.H2Spec,
    outcome: Outcome,
    settings: H2ServerSettings = H2ServerSettings.Default,
    respond: Respond = Respond.Never,
): ServedRow {
    val main = H2SpecFixtures.fixture(id).connections.last()
    return ServedRow(id, main.phases.map { it.bytes().toByteArray() }, outcome, main.hello().toByteArray(), settings, respond)
}

private fun ReadBuffer.toByteArray(): ByteArray = ByteArray(remaining()) { readByte() }

private val servedPingProbe = Served(pings = listOf(pingAck0))

/** The rows of h2spec's server run (generic, http2, hpack: 147 cases) as our server answers them, plus the frame-level rows of the H2 table that need no stream. */
internal val servedRows: List<ServedRow> =
    listOf(
        // generic 1 / http2 3.5: the client's connection preface
        served(generic("1", 1), Ignored),
        served(http("3.5", 1), Ignored),
        served(http("3.5", 2), conn(H2Code.ProtocolError, H2Violation.Settings.PrefaceNotSettings)),
        // 4.1: unknown type, undefined flags and the reserved bit are ignored, and the connection still works
        served(http("4.1", 1), servedPingProbe),
        served(http("4.1", 2), servedPingProbe),
        served(http("4.1", 3), servedPingProbe),
        // 4.2: 2^14 octets is accepted; a larger frame is a connection error
        served(http("4.2", 1), Served(log = listOf(reqPost, endOf(16_384)))),
        served(http("4.2", 2), conn(H2Code.FrameSizeError, H2Violation.Frame.FrameTooLarge)),
        served(http("4.2", 3), conn(H2Code.FrameSizeError, H2Violation.Frame.FrameTooLarge)),
        // 4.3: a header block that does not decode fails the connection; a header block is contiguous
        served(http("4.3", 1), conn(H2Code.CompressionError, H2Violation.Hpack.Truncated)),
        served(http("4.3", 2), continuation),
        served(http("4.3", 3), continuation),
        // 5.1: idle
        served(http("5.1", 1), idle),
        served(http("5.1", 2), idle),
        served(http("5.1", 3), idle),
        served(http("5.1", 4), continuation),
        // 5.1: half-closed (remote): the request ended, the answer is not given
        served(http("5.1", 5), Reset(1, H2Code.StreamClosed, listOf(reqGet, end0, "ended 1 Violated:Http2/Frame/StreamClosed"))),
        served(http("5.1", 6), Reset(1, H2Code.StreamClosed, listOf(reqGet, end0, "ended 1 Violated:Http2/Frame/StreamClosed"))),
        served(http("5.1", 7), continuation),
        // 5.1: closed by the client's own reset
        served(
            http("5.1", 8),
            Reset(
                1,
                H2Code.StreamClosed,
                listOf("request 1 GET /", "contentEnded 1 PeerReset:CANCEL(0x8)", "ended 1 PeerReset:CANCEL(0x8)"),
            ),
        ),
        served(
            http("5.1", 9),
            Reset(
                1,
                H2Code.StreamClosed,
                listOf("request 1 GET /", "contentEnded 1 PeerReset:CANCEL(0x8)", "ended 1 PeerReset:CANCEL(0x8)"),
            ),
        ),
        served(http("5.1", 10), continuation),
        // 5.1: closed, both sides ended (the answer went out between the two steps)
        served(http("5.1", 11), conn(H2Code.StreamClosed, H2Violation.Frame.StreamClosed), respond = Respond.Empty),
        served(http("5.1", 12), conn(H2Code.StreamClosed, H2Violation.Frame.StreamClosed), respond = Respond.Empty),
        served(http("5.1", 13), continuation, respond = Respond.Empty),
        // 5.1.1: ids are odd and rise
        served(http("5.1.1", 1), idle),
        served(http("5.1.1", 2), conn(H2Code.ProtocolError, H2Violation.Frame.StreamIdOrder), respond = Respond.Empty),
        // 5.1.2: a stream past MAX_CONCURRENT_STREAMS is refused, and nothing else is lost
        served(
            http("5.1.2", 1),
            // the tool opens streams 1..199 (the server's 100 concurrent) and the 201st is refused; the server's own reset of it is the whole answer
            Reset(
                201,
                H2Code.RefusedStream,
                (1..199 step 2).flatMap { listOf("request $it GET /", "contentEnded $it PeerFinished bytes=0") },
            ),
        ),
        // 5.3.1: RFC 9113 §5.3.2 retired the priority tree; a stream that depends on itself is not an error here
        served(http("5.3.1", 1), Served(log = listOf(reqGet, end0))),
        served(http("5.3.1", 2), Ignored),
        // 5.4.1: an invalid PING (on a stream) fails the connection with a GOAWAY
        served(http("5.4.1", 1), zeroStream),
        served(http("5.4.1", 2), zeroStream),
        // 5.5: unknown frames are ignored, but not inside a header block
        served(http("5.5", 1), servedPingProbe),
        served(http("5.5", 2), continuation),
        // 6.1: DATA
        served(http("6.1", 1), zeroStream),
        served(
            http("6.1", 2),
            Reset(
                1,
                H2Code.StreamClosed,
                listOf("request 1 POST /", "contentEnded 1 PeerFinished bytes=0", "ended 1 Violated:Http2/Frame/StreamClosed"),
            ),
        ),
        served(http("6.1", 3), conn(H2Code.ProtocolError, H2Violation.Frame.PaddingTooLong)),
        // 6.2: HEADERS
        served(http("6.2", 1), continuation),
        served(http("6.2", 2), continuation),
        served(http("6.2", 3), zeroStream),
        served(http("6.2", 4), conn(H2Code.ProtocolError, H2Violation.Frame.PaddingTooLong)),
        // 6.3: PRIORITY
        served(http("6.3", 1), zeroStream),
        served(
            http("6.3", 2),
            Reset(
                1,
                H2Code.FrameSizeError,
                listOf("request 1 GET /", "contentEnded 1 PeerFinished bytes=0", "ended 1 Violated:Http2/Frame/FrameSizeForType"),
            ),
        ),
        // 6.4: RST_STREAM
        served(http("6.4", 1), zeroStream),
        served(http("6.4", 2), idle),
        served(http("6.4", 3), conn(H2Code.FrameSizeError, H2Violation.Frame.FrameSizeForType)),
        // 6.5: SETTINGS
        served(http("6.5", 1), conn(H2Code.FrameSizeError, H2Violation.Settings.SettingsAckWithPayload)),
        served(http("6.5", 2), zeroStream),
        served(http("6.5", 3), conn(H2Code.FrameSizeError, H2Violation.Frame.FrameSizeForType)),
        served(http("6.5.2", 1), conn(H2Code.ProtocolError, H2Violation.Settings.SettingValue)),
        served(http("6.5.2", 2), conn(H2Code.FlowControlError, H2Violation.Flow.WindowOverflow)),
        served(http("6.5.2", 3), conn(H2Code.ProtocolError, H2Violation.Settings.SettingValue)),
        served(http("6.5.2", 4), conn(H2Code.ProtocolError, H2Violation.Settings.SettingValue)),
        served(http("6.5.2", 5), Served(pings = listOf("0000000000000000"), settingsAcks = 1)),
        served(
            http("6.5.3", 1),
            Served(
                log = listOf("request 1 GET /", "contentEnded 1 PeerFinished bytes=0"),
                answered = listOf("1:200"),
                data = listOf("0"),
                settingsAcks = 1,
            ),
            respond = Respond.With("0123456789"),
        ),
        served(http("6.5.3", 2), Served(settingsAcks = 1)),
        // 6.7: PING is answered with its payload; a PING ACK is not answered
        served(http("6.7", 1), Served(pings = listOf("6832737065630000"))),
        served(http("6.7", 2), Served(pings = listOf("6832737065630000"))),
        served(http("6.7", 3), zeroStream),
        served(http("6.7", 4), conn(H2Code.FrameSizeError, H2Violation.Frame.FrameSizeForType)),
        served(http("6.8", 1), zeroStream),
        // 6.9: WINDOW_UPDATE
        served(http("6.9", 1), conn(H2Code.ProtocolError, H2Violation.Flow.ZeroWindowIncrement)),
        served(
            http("6.9", 2),
            Reset(
                1,
                H2Code.ProtocolError,
                listOf(
                    "request 1 GET /",
                    "contentEnded 1 Violated:Http2/Flow/ZeroWindowIncrement",
                    "ended 1 Violated:Http2/Flow/ZeroWindowIncrement",
                ),
            ),
        ),
        served(http("6.9", 3), conn(H2Code.FrameSizeError, H2Violation.Frame.FrameSizeForType)),
        // 6.9.1: windows
        served(
            http("6.9.1", 1),
            Served(
                log = listOf("request 1 GET /", "contentEnded 1 PeerFinished bytes=0"),
                answered = listOf("1:200"),
                data = listOf("0"),
                settingsAcks = 1,
            ),
            respond = Respond.With("0123456789"),
        ),
        served(http("6.9.1", 2), conn(H2Code.FlowControlError, H2Violation.Flow.WindowOverflow)),
        served(
            http("6.9.1", 3),
            Reset(
                1,
                H2Code.FlowControlError,
                listOf(
                    "request 1 GET /",
                    "contentEnded 1 Violated:Http2/Flow/WindowOverflow",
                    "ended 1 Violated:Http2/Flow/WindowOverflow",
                ),
            ),
        ),
        // 6.9.2: INITIAL_WINDOW_SIZE changed with a response in flight moves its window by the difference
        served(
            http("6.9.2", 1),
            Served(
                log = listOf("request 1 GET /", "contentEnded 1 PeerFinished bytes=0"),
                answered = listOf("1:200"),
                data = listOf("0"),
                settingsAcks = 2,
            ),
            respond = Respond.With("0123456789"),
        ),
        served(
            http("6.9.2", 2),
            Served(
                log = listOf("request 1 GET /", "contentEnded 1 PeerFinished bytes=0"),
                answered = listOf("1:200"),
                data = listOf("012", "3"),
                settingsAcks = 2,
            ),
            respond = Respond.With("0123456789"),
        ),
        served(http("6.9.2", 3), conn(H2Code.FlowControlError, H2Violation.Flow.WindowOverflow)),
        // 6.10: CONTINUATION
        served(http("6.10", 1), Served(log = listOf("request 1 GET /", "contentEnded 1 PeerFinished bytes=0"))),
        served(http("6.10", 2), continuation),
        served(http("6.10", 3), continuation),
        served(http("6.10", 4), continuation),
        served(http("6.10", 5), continuation),
        served(http("6.10", 6), continuation),
        // 7: unknown error codes are read as themselves
        served(http("7", 1), Served(pings = listOf("6832737065630000"))),
        served(
            http("7", 2),
            Served(
                log = listOf("request 1 POST /", "contentEnded 1 PeerReset:UNKNOWN(0xff)", "ended 1 PeerReset:UNKNOWN(0xff)"),
                pings = listOf("0000000000000000"),
            ),
        ),
        // 8.1: a second HEADERS that does not end the request
        served(
            http("8.1", 1),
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
        served(http("8.1.2", 1), malformedFields),
        served(http("8.1.2.1", 1), malformedFields),
        served(http("8.1.2.1", 2), malformedFields),
        served(
            http("8.1.2.1", 3),
            Reset(
                1,
                H2Code.ProtocolError,
                listOf(
                    "request 1 POST /",
                    "contentEnded 1 Violated:Http2/Message/UnexpectedHeaders",
                    "ended 1 Violated:Http2/Message/UnexpectedHeaders",
                ),
            ),
        ),
        served(http("8.1.2.1", 4), malformedFields),
        served(http("8.1.2.2", 1), malformedFields),
        served(http("8.1.2.2", 2), malformedFields),
        served(http("8.1.2.3", 1), malformedFields),
        served(http("8.1.2.3", 2), malformedFields),
        served(http("8.1.2.3", 3), malformedFields),
        served(http("8.1.2.3", 4), malformedFields),
        served(http("8.1.2.3", 5), malformedFields),
        served(http("8.1.2.3", 6), malformedFields),
        served(http("8.1.2.3", 7), malformedFields),
        served(
            http("8.1.2.6", 1),
            Reset(
                1,
                H2Code.ProtocolError,
                listOf(reqPost, "contentEnded 1 Violated:Http2/Message/ContentLength", "ended 1 Violated:Http2/Message/ContentLength"),
            ),
        ),
        served(
            http("8.1.2.6", 2),
            Reset(
                1,
                H2Code.ProtocolError,
                listOf(reqPost, "contentEnded 1 Violated:Http2/Message/ContentLength", "ended 1 Violated:Http2/Message/ContentLength"),
            ),
        ),
        // 8.2: a client never pushes
        served(http("8.2", 1), conn(H2Code.ProtocolError, H2Violation.Frame.PushDisabled)),
        // hpack
        served(hpack("2.3.3", 1), conn(H2Code.CompressionError, H2Violation.Hpack.Index)),
        served(hpack("2.3.3", 2), conn(H2Code.CompressionError, H2Violation.Hpack.Index)),
        served(hpack("4.2", 1), conn(H2Code.CompressionError, H2Violation.Hpack.TableSize)),
        served(hpack("5.2", 1), conn(H2Code.CompressionError, H2Violation.Hpack.Huffman)),
        served(hpack("5.2", 2), conn(H2Code.CompressionError, H2Violation.Hpack.Huffman)),
        served(hpack("5.2", 3), conn(H2Code.CompressionError, H2Violation.Hpack.Huffman)),
        served(hpack("6.1", 1), conn(H2Code.CompressionError, H2Violation.Hpack.Index)),
        served(hpack("6.3", 1), conn(H2Code.CompressionError, H2Violation.Hpack.TableSize)),
        // generic 2: frames on a stream the request has finished
        served(generic("2", 1), Served(pings = listOf("0000000000000000"))),
        served(generic("2", 2), Served(log = listOf("request 1 GET /", "contentEnded 1 PeerFinished bytes=0"), settingsAcks = 1)),
        served(generic("2", 3), Served(log = listOf("request 1 GET /", "contentEnded 1 PeerFinished bytes=0"), settingsAcks = 1)),
        served(
            generic("2", 4),
            Served(
                log = listOf("request 1 GET /", "contentEnded 1 PeerFinished bytes=0", "ended 1 PeerReset:CANCEL(0x8)"),
                pings = listOf("0000000000000000"),
            ),
        ),
        served(
            generic("2", 5),
            Served(log = listOf("request 1 GET /", "contentEnded 1 PeerFinished bytes=0"), pings = listOf("0000000000000000")),
        ),
        // generic 3: every kind of valid frame a client sends
        served(generic("3.1", 1), Served(log = listOf(reqPost, endOf(4)))),
        served(generic("3.1", 2), Served(log = listOf(reqPost, endOf(8)))),
        served(generic("3.1", 3), Served(log = listOf(reqPost, endOf(4)))),
        served(generic("3.2", 1), Served(log = listOf(reqGet, end0))),
        served(generic("3.2", 2), Served(log = listOf(reqGet, end0))),
        served(generic("3.2", 3), Served(log = listOf(reqGet, end0))),
        served(generic("3.3", 1), Served(log = listOf("request 1 GET /", "contentEnded 1 PeerFinished bytes=0"))),
        served(generic("3.3", 2), Served(log = listOf("request 1 GET /", "contentEnded 1 PeerFinished bytes=0"))),
        served(generic("3.3", 3), Served(log = listOf("request 1 GET /", "contentEnded 1 PeerFinished bytes=0"))),
        served(generic("3.3", 4), Served(log = listOf("request 1 GET /", "contentEnded 1 PeerFinished bytes=0"))),
        served(generic("3.3", 5), Served(log = listOf(reqGet, end0))),
        served(
            generic("3.4", 1),
            Served(
                log = listOf("request 1 GET /", "contentEnded 1 PeerReset:CANCEL(0x8)", "ended 1 PeerReset:CANCEL(0x8)"),
                pings = listOf("0000000000000000"),
            ),
        ),
        served(generic("3.5", 1), Served(settingsAcks = 1)),
        served(generic("3.7", 1), Served(pings = listOf("6832737065630000"))),
        served(generic("3.8", 1), Served(pings = listOf("6832737065630000"))),
        served(generic("3.9", 1), Served(pings = listOf("0000000000000000"))),
        served(generic("3.9", 2), Served(log = listOf("request 1 GET /", "contentEnded 1 PeerFinished bytes=0"))),
        served(generic("3.10", 1), Served(log = listOf(reqGet, end0))),
        served(generic("3.10", 2), Served(log = listOf(reqGet, end0))),
        // generic 4: whole exchanges, by method
        served(
            generic("4", 1),
            Served(log = listOf(reqGet, end0, "ended 1 WeFinished"), answered = listOf("1:200"), data = listOf("ok", "")),
            respond = Respond.With("ok"),
        ),
        served(
            generic("4", 2),
            Served(log = listOf("request 1 HEAD /", end0, "ended 1 WeFinished"), answered = listOf("1:200")),
            respond = Respond.With("ok"),
        ),
        served(
            generic("4", 3),
            Served(
                log = listOf("request 1 POST /", "contentEnded 1 PeerFinished bytes=4", "ended 1 WeFinished"),
                answered = listOf("1:200"),
                data = listOf("ok", ""),
            ),
            respond = Respond.AtEnd("ok"),
        ),
        served(
            generic("4", 4),
            Served(
                log = listOf("request 1 POST /", "contentEnded 1 PeerFinished bytes=4 trailers=[x-test=ok]", "ended 1 WeFinished"),
                answered = listOf("1:200"),
                data = listOf("ok", ""),
            ),
            respond = Respond.AtEnd("ok"),
        ),
        // generic 5: every representation of RFC 7541 §6, in a request (Huffman strings are RFC 7541 appendix C.4.3's)
        served(generic("5", 1), Served(log = listOf(reqGet, end0))),
        served(generic("5", 2), Served(log = listOf(reqGet, end0))),
        served(generic("5", 3), Served(log = listOf(reqGet, end0))),
        served(generic("5", 4), Served(log = listOf(reqGet, end0))),
        served(generic("5", 5), Served(log = listOf(reqGet, end0))),
        served(generic("5", 6), Served(log = listOf(reqGet, end0))),
        served(generic("5", 7), Served(log = listOf(reqGet, end0))),
        served(generic("5", 8), Served(log = listOf(reqGet, end0))),
        served(generic("5", 9), Served(log = listOf(reqGet, end0))),
        served(generic("5", 10), Served(log = listOf(reqGet, end0))),
        served(generic("5", 11), Served(log = listOf(reqGet, end0))),
        served(generic("5", 12), Served(log = listOf(reqGet, end0))),
        served(generic("5", 13), Served(log = listOf(reqGet, end0))),
        served(generic("5", 14), Served(log = listOf(reqGet, end0))),
        served(generic("5", 15), Served(log = listOf(reqGet, end0))),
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
internal abstract class ServerConformanceTest(
    /** Which of the [SERVED_SLICES] tests that together run every row this one is: it has the rows whose place leaves [slice]. */
    private val slice: Int,
) : ConformanceTable<Outcome>("h2-served-$slice") {
    override val workBudget get() = WorkBudget(base = 96, perByte = 60)

    internal val rows: List<ServedRow> = servedRows + reusedRows(ConformanceTest().rows)

    override val cases: List<Case<Outcome>> =
        rows
            .filterIndexed { index, _ -> index % SERVED_SLICES == slice }
            .map { row -> Case(row.id, script { for (p in row.phases) peer(buffer(p)) }, row.outcome) }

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

// A browser run gives a test 2 s, and the whole table at every split took more: six tests of a sixth of its rows each. The ledger below
// finds every case in one of them, so a slice that is missing is red there.
internal class ServerConformanceSlice0 : ServerConformanceTest(0)

internal class ServerConformanceSlice1 : ServerConformanceTest(1)

internal class ServerConformanceSlice2 : ServerConformanceTest(2)

internal class ServerConformanceSlice3 : ServerConformanceTest(3)

internal class ServerConformanceSlice4 : ServerConformanceTest(4)

internal class ServerConformanceSlice5 : ServerConformanceTest(5)

private const val SERVED_SLICES = 6

private fun ByteArray.toHex(): String = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

/**
 * h2spec's server run (generic, http2, hpack: 147 cases) against this server: every case a row of the served table with h2spec's own
 * id, bytes and answer, each green, two of them a fingerprinted deviation (RFC 9113 §5.3 retired the priority tree).
 */
internal class H2SpecServedLedgerTest : LedgerSuite() {
    // Named classes: Kotlin/Native's compiler fails on an anonymous object of a class with tests.
    override val tables: List<ConformanceTable<*>> =
        listOf(
            ServerConformanceSlice0(),
            ServerConformanceSlice1(),
            ServerConformanceSlice2(),
            ServerConformanceSlice3(),
            ServerConformanceSlice4(),
            ServerConformanceSlice5(),
        )

    /** The slice that runs [case]; a case no slice runs is named by the ledger's own check. */
    private fun tableOf(case: CaseId): String = tables.firstOrNull { table -> table.cases.any { it.id == case } }?.name ?: "h2-served"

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
                    deviates(tableOf(case), case, selfDependence(servedRows.first { it.id == case }.outcome))
                } else {
                    inProcess(tableOf(case), case)
                }
            }
        }
}
