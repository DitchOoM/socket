package com.ditchoom.http.h2

import com.ditchoom.buffer.bytes
import com.ditchoom.http.Method
import com.ditchoom.outcome.End
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.script
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** How the client ends a row: fail the connection (RFC 9113 5.4.1), reset the stream (5.4.2), carry on, or [Odd] (observed only). */
internal sealed interface Outcome

internal data class Connection(
    val code: H2Code,
    val rule: H2Violation,
) : Outcome

internal data class Stream(
    val code: H2Code,
    val rule: H2Violation,
) : Outcome

internal data object Ignored : Outcome

/**
 * The client carried on, and what it showed: the SETTINGS ACKs it wrote, the PING ACKs (payloads in hex), the head it delivered
 * how the exchange ended (`null` while it runs), and whether the connection still answers a PING afterwards (h2spec's own liveness
 * check; a GOAWAY from the server ends that). A row that shows none of these and is alive expects [Ignored].
 */
internal data class Carried(
    val settingsAcks: Int = 0,
    val pings: List<String> = emptyList(),
    val head: String? = null,
    val end: String? = null,
    val alive: Boolean = true,
) : Outcome

/** What a run showed that no row may expect: a GOAWAY with the wrong verdict, a link that ended. */
internal data class Odd(
    val what: String,
) : Outcome

/**
 * RFC 9113 and RFC 7541 rule by rule: one row per rule, the bytes a server sends after its preface with stream 1 open
 * (a GET), and what the client must do: fail the connection with a GOAWAY code (§5.4.1), reset the stream with a code
 * (§5.4.2), or carry on. Each row is also checked at every split of its bytes.
 */
internal class ConformanceTest : ConformanceTable<Outcome>("h2") {
    override val workBudget get() = WorkBudget(base = 16, perByte = 14)

    /** `:status` 200 and a field `x` of 12 000 bytes: the literal's length takes two continuation bytes (RFC 7541 section 5.1). */
    private val longBlock: ByteArray =
        status200 + bytes(0x00, 1) + ascii("x") + bytes(0x7F, 0x80 or ((12_000 - 127) and 0x7F), (12_000 - 127) ushr 7) +
            ascii("a".repeat(12_000))

    internal val rows =
        listOf<Row>(
            // §3.4, §4: the preface and frame sizes
            Row(
                "3.4 first frame not SETTINGS",
                frame(PING, 0, 0, ByteArray(8)),
                Connection(H2Code.ProtocolError, H2Violation.Settings.PrefaceNotSettings),
                hello = ByteArray(0),
            ),
            Row(
                "4.2 frame above MAX_FRAME_SIZE",
                frame(DATA, 0, 1, ByteArray(16_385)),
                Connection(H2Code.FrameSizeError, H2Violation.Frame.FrameTooLarge),
            ),
            Row("4.1 unknown frame type ignored", frame(0x42, 0xFF, 1, ascii("whatever")), Ignored),
            // §6.1 DATA
            Row("6.1 DATA on stream 0", frame(DATA, 0, 0, ascii("x")), Connection(H2Code.ProtocolError, H2Violation.Frame.WrongStreamZero)),
            Row(
                "6.1 DATA padding too long",
                headers(1, 0, status200) + frame(DATA, PADDED, 1, bytes(3) + ascii("ab")),
                Connection(H2Code.ProtocolError, H2Violation.Frame.PaddingTooLong),
            ),
            Row(
                "6.1 DATA before the response head",
                frame(DATA, 0, 1, ascii("x")),
                Stream(H2Code.ProtocolError, H2Violation.Message.UnexpectedData),
            ),
            Row(
                "5.1 DATA on an idle stream",
                frame(DATA, 0, 3, ascii("x")),
                Connection(H2Code.ProtocolError, H2Violation.Frame.IdleStream),
            ),
            // §6.2 HEADERS
            Row(
                "6.2 HEADERS on stream 0",
                headers(0, END_STREAM, status200),
                Connection(H2Code.ProtocolError, H2Violation.Frame.WrongStreamZero),
            ),
            Row(
                "5.1.1 HEADERS on an even (server) stream",
                headers(2, END_STREAM, status200),
                Connection(H2Code.ProtocolError, H2Violation.Frame.IdleStream),
            ),
            Row(
                "6.2 HEADERS padding too long",
                frame(HEADERS, PADDED or END_HEADERS, 1, bytes(9) + status200),
                Connection(H2Code.ProtocolError, H2Violation.Frame.PaddingTooLong),
            ),
            // §6.3 PRIORITY (deprecated: read and ignored)
            Row("6.3 PRIORITY ignored", frame(PRIORITY, 0, 1, bytes(0, 0, 0, 0, 16)), Ignored),
            Row(
                "6.3 PRIORITY on stream 0",
                frame(PRIORITY, 0, 0, bytes(0, 0, 0, 0, 16)),
                Connection(H2Code.ProtocolError, H2Violation.Frame.WrongStreamZero),
            ),
            Row(
                "6.3 PRIORITY of the wrong size",
                frame(PRIORITY, 0, 1, bytes(0, 0, 0)),
                Stream(H2Code.FrameSizeError, H2Violation.Frame.FrameSizeForType),
            ),
            // §6.4 RST_STREAM
            Row(
                "6.4 RST_STREAM on stream 0",
                frame(RST_STREAM, 0, 0, int32(0)),
                Connection(H2Code.ProtocolError, H2Violation.Frame.WrongStreamZero),
            ),
            Row(
                "6.4 RST_STREAM of the wrong size",
                frame(RST_STREAM, 0, 1, bytes(0, 0)),
                Connection(H2Code.FrameSizeError, H2Violation.Frame.FrameSizeForType),
            ),
            Row(
                "6.4 RST_STREAM on an idle stream",
                frame(RST_STREAM, 0, 5, int32(0)),
                Connection(H2Code.ProtocolError, H2Violation.Frame.IdleStream),
            ),
            // §6.5 SETTINGS
            Row(
                "6.5 SETTINGS not a multiple of 6",
                frame(SETTINGS, 0, 0, bytes(0, 1, 0, 0, 0)),
                Connection(H2Code.FrameSizeError, H2Violation.Frame.FrameSizeForType),
            ),
            Row("6.5 SETTINGS on a stream", frame(SETTINGS, 0, 1), Connection(H2Code.ProtocolError, H2Violation.Frame.WrongStreamZero)),
            Row(
                "6.5 SETTINGS ACK with a payload",
                frame(SETTINGS, ACK, 0, bytes(0, 1, 0, 0, 0, 0)),
                Connection(H2Code.FrameSizeError, H2Violation.Settings.SettingsAckWithPayload),
            ),
            Row(
                "6.5.2 ENABLE_PUSH = 1 from a server",
                settings(0x2 to 1L),
                Connection(H2Code.ProtocolError, H2Violation.Settings.SettingValue),
            ),
            Row(
                "6.5.2 MAX_FRAME_SIZE below 2^14",
                settings(0x5 to 100L),
                Connection(H2Code.ProtocolError, H2Violation.Settings.SettingValue),
            ),
            Row(
                "6.5.2 MAX_FRAME_SIZE above 2^24-1",
                settings(0x5 to (1L shl 24)),
                Connection(H2Code.ProtocolError, H2Violation.Settings.SettingValue),
            ),
            Row(
                "6.5.2 INITIAL_WINDOW_SIZE above 2^31-1",
                settings(0x4 to (1L shl 31)),
                Connection(H2Code.FlowControlError, H2Violation.Flow.WindowOverflow),
            ),
            Row("6.5.2 an unknown setting is ignored", settings(0x99 to 7L), Carried(settingsAcks = 1)),
            // §6.6 PUSH_PROMISE
            Row(
                "8.4 PUSH_PROMISE with push disabled",
                frame(PUSH_PROMISE, END_HEADERS, 1, int32(2) + status200),
                Connection(H2Code.ProtocolError, H2Violation.Frame.PushDisabled),
            ),
            // §6.7 PING
            Row(
                "6.7 PING of the wrong size",
                frame(PING, 0, 0, ByteArray(7)),
                Connection(H2Code.FrameSizeError, H2Violation.Frame.FrameSizeForType),
            ),
            Row(
                "6.7 PING on a stream",
                frame(PING, 0, 1, ByteArray(8)),
                Connection(H2Code.ProtocolError, H2Violation.Frame.WrongStreamZero),
            ),
            // §6.8 GOAWAY
            Row(
                "6.8 GOAWAY on a stream",
                frame(GOAWAY, 0, 1, int32(0) + int32(0)),
                Connection(H2Code.ProtocolError, H2Violation.Frame.WrongStreamZero),
            ),
            Row(
                "6.8 GOAWAY too short",
                frame(GOAWAY, 0, 0, int32(0)),
                Connection(H2Code.FrameSizeError, H2Violation.Frame.FrameSizeForType),
            ),
            // §6.9 WINDOW_UPDATE
            Row(
                "6.9 WINDOW_UPDATE of 0 on the connection",
                frame(WINDOW_UPDATE, 0, 0, int32(0)),
                Connection(H2Code.ProtocolError, H2Violation.Flow.ZeroWindowIncrement),
            ),
            Row(
                "6.9 WINDOW_UPDATE of 0 on a stream",
                frame(WINDOW_UPDATE, 0, 1, int32(0)),
                Stream(H2Code.ProtocolError, H2Violation.Flow.ZeroWindowIncrement),
            ),
            Row(
                "6.9.1 connection window past 2^31-1",
                frame(WINDOW_UPDATE, 0, 0, int32(Int.MAX_VALUE.toLong())),
                Connection(H2Code.FlowControlError, H2Violation.Flow.WindowOverflow),
            ),
            Row(
                "6.9.1 stream window past 2^31-1",
                frame(WINDOW_UPDATE, 0, 1, int32(Int.MAX_VALUE.toLong())),
                Stream(H2Code.FlowControlError, H2Violation.Flow.WindowOverflow),
            ),
            Row(
                "6.9 WINDOW_UPDATE of the wrong size",
                frame(WINDOW_UPDATE, 0, 0, bytes(0, 0, 1)),
                Connection(H2Code.FrameSizeError, H2Violation.Frame.FrameSizeForType),
            ),
            // §6.10 CONTINUATION
            Row(
                "6.10 CONTINUATION without a HEADERS",
                frame(CONTINUATION, END_HEADERS, 1, status200),
                Connection(H2Code.ProtocolError, H2Violation.Frame.ExpectedContinuation),
            ),
            Row(
                "6.10 another frame inside a header block",
                frame(HEADERS, 0, 1, status200) + frame(PING, 0, 0, ByteArray(8)),
                Connection(H2Code.ProtocolError, H2Violation.Frame.ExpectedContinuation),
            ),
            Row(
                "6.10 CONTINUATION of another stream",
                frame(HEADERS, 0, 1, status200) + frame(CONTINUATION, END_HEADERS, 3, ByteArray(0)),
                Connection(H2Code.ProtocolError, H2Violation.Frame.ExpectedContinuation),
            ),
            // §8.1, §8.2, §8.3: malformed responses
            Row(
                "8.3.2 no :status",
                headers(1, END_STREAM, literal("x", "1")),
                Stream(H2Code.ProtocolError, H2Violation.Message.MalformedStatus),
            ),
            Row(
                "8.3.2 two :status",
                headers(1, END_STREAM, status200, status("204")),
                Stream(H2Code.ProtocolError, H2Violation.Message.MalformedStatus),
            ),
            Row(
                "8.3.2 :status not three digits",
                headers(1, END_STREAM, status("2000")),
                Stream(H2Code.ProtocolError, H2Violation.Message.MalformedStatus),
            ),
            Row(
                "8.6 101 is not allowed",
                headers(1, END_STREAM, status("101")),
                Stream(H2Code.ProtocolError, H2Violation.Message.MalformedStatus),
            ),
            Row(
                "8.3 a request pseudo-field in a response",
                headers(1, END_STREAM, status200, bytes(0x84)),
                Stream(H2Code.ProtocolError, H2Violation.Message.MalformedFields),
            ),
            Row(
                "8.3 a pseudo-field after a regular one",
                headers(1, END_STREAM, literal("x", "1"), status200),
                Stream(H2Code.ProtocolError, H2Violation.Message.MalformedFields),
            ),
            Row(
                "8.2.1 an upper-case name",
                headers(1, END_STREAM, status200, literal("X-Up", "1")),
                Stream(H2Code.ProtocolError, H2Violation.Message.MalformedFields),
            ),
            Row(
                "8.2.1 a value with a leading space",
                headers(1, END_STREAM, status200, literal("x", " 1")),
                Stream(H2Code.ProtocolError, H2Violation.Message.MalformedFields),
            ),
            Row(
                "8.2.1 a value with CR LF",
                headers(1, END_STREAM, status200, literal("x", "a\r\nb: c")),
                Stream(H2Code.ProtocolError, H2Violation.Message.MalformedFields),
            ),
            Row(
                "8.2.2 a connection-specific field",
                headers(1, END_STREAM, status200, literal("connection", "close")),
                Stream(H2Code.ProtocolError, H2Violation.Message.MalformedFields),
            ),
            Row(
                "8.2.2 transfer-encoding",
                headers(1, END_STREAM, status200, literal("transfer-encoding", "chunked")),
                Stream(H2Code.ProtocolError, H2Violation.Message.MalformedFields),
            ),
            Row(
                "8.1.1 content shorter than content-length",
                headers(1, 0, status200, literal("content-length", "5")) + data(1, "abc", END_STREAM),
                Stream(H2Code.ProtocolError, H2Violation.Message.ContentLength),
            ),
            Row(
                "8.1.1 content longer than content-length",
                headers(1, 0, status200, literal("content-length", "2")) + data(1, "abc", END_STREAM),
                Stream(H2Code.ProtocolError, H2Violation.Message.ContentLength),
            ),
            Row(
                "8.1.1 content-length without content",
                headers(1, END_STREAM, status200, literal("content-length", "5")),
                Stream(H2Code.ProtocolError, H2Violation.Message.ContentLength),
            ),
            Row(
                "8.1.1 content-lengths that disagree",
                headers(1, 0, status200, literal("content-length", "1"), literal("content-length", "2")),
                Stream(H2Code.ProtocolError, H2Violation.Message.ContentLength),
            ),
            Row(
                "8.1 trailers that do not end the stream",
                headers(1, 0, status200) + headers(1, 0, literal("x", "1")),
                Stream(H2Code.ProtocolError, H2Violation.Message.UnexpectedHeaders),
            ),
            Row(
                "8.1 a 1xx that ends the stream",
                headers(1, END_STREAM, status("100")),
                Stream(H2Code.ProtocolError, H2Violation.Message.MalformedStatus),
            ),
            Row(
                "8.1 pseudo-fields in trailers",
                headers(1, 0, status200) + headers(1, END_STREAM, status200),
                Stream(H2Code.ProtocolError, H2Violation.Message.MalformedFields),
            ),
            // RFC 7541: decoding errors are connection errors of type COMPRESSION_ERROR (RFC 9113 §4.3)
            Row("7541 2.3.3 index 0", headers(1, END_STREAM, bytes(0x80)), Connection(H2Code.CompressionError, H2Violation.Hpack.Index)),
            Row(
                "7541 2.3.3 index past both tables",
                headers(1, END_STREAM, bytes(0xBE)),
                Connection(H2Code.CompressionError, H2Violation.Hpack.Index),
            ),
            Row(
                "7541 5.1 an integer cut short",
                headers(1, END_STREAM, bytes(0xFF)),
                Connection(H2Code.CompressionError, H2Violation.Hpack.Truncated),
            ),
            Row(
                "7541 5.1 an integer too large",
                headers(1, END_STREAM, bytes(0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0x7F)),
                Connection(H2Code.CompressionError, H2Violation.Hpack.Truncated),
            ),
            Row(
                "7541 5.2 a string past the block",
                headers(1, END_STREAM, bytes(0x00, 0x05, 0x61)),
                Connection(H2Code.CompressionError, H2Violation.Hpack.Truncated),
            ),
            Row(
                "7541 5.2 Huffman padding not all ones",
                headers(1, END_STREAM, status200, bytes(0x00, 0x81, 0x00, 0x00)),
                Connection(H2Code.CompressionError, H2Violation.Hpack.Huffman),
            ),
            Row(
                "7541 5.2 Huffman padding past 7 bits",
                headers(1, END_STREAM, status200, bytes(0x00, 0x82, 0x1F, 0xFF, 0x00)),
                Connection(H2Code.CompressionError, H2Violation.Hpack.Huffman),
            ),
            Row(
                "7541 5.2 EOS inside a Huffman string",
                headers(1, END_STREAM, status200, bytes(0x00, 0x84, 0xFF, 0xFF, 0xFF, 0xFF)),
                Connection(H2Code.CompressionError, H2Violation.Hpack.Huffman),
            ),
            Row(
                "7541 4.2 table size above the setting",
                headers(1, END_STREAM, bytes(0x3F, 0xE2, 0x1F) + status200),
                Connection(H2Code.CompressionError, H2Violation.Hpack.TableSize),
            ),
            Row(
                "7541 4.2 table size update after a field",
                headers(1, END_STREAM, status200, bytes(0x20)),
                Connection(H2Code.CompressionError, H2Violation.Hpack.TableSize),
            ),
            Row(
                "7541 4.2 table size update at the start",
                headers(1, END_STREAM, bytes(0x20) + status200),
                Carried(head = "200 []", end = "PeerFinished"),
            ),
            // Long inputs: the byte-by-byte run of these is what a parser that holds or re-reads per arrival fails.
            Row(
                "4.2 a DATA frame of exactly MAX_FRAME_SIZE is read whole however it arrives",
                headers(1, 0, status200) + frame(DATA, 0, 1, ByteArray(16_384)),
                Carried(head = "200 []"),
            ),
            Row(
                "6.10 a header block of 12000 bytes continued across frames is decoded whole however it arrives",
                longBlock.let {
                    frame(HEADERS, 0, 1, it.copyOfRange(0, 5_000)) +
                        frame(CONTINUATION, END_HEADERS, 1, it.copyOfRange(5_000, it.size))
                },
                Carried(head = "200 [x=${"a".repeat(12_000)}]"),
            ),
        ) + h2specRows + h2specTwinRows

    override val cases: List<Case<Outcome>> =
        rows.map { row -> Case(row.id, script { peer(buffer(row.bytes)) }, row.outcome) }

    private val helloOf: Map<CaseId, ByteArray> = rows.associate { it.id to it.hello }
    private val methodOf: Map<CaseId, Method> = rows.associate { it.id to it.method }

    /** What the client did with the row's bytes: failed the connection, reset the stream, carried on, or something else. */
    override fun observe(
        case: Case<Outcome>,
        steps: List<Step>,
    ): Outcome {
        // A harness zero-fills two buffers of its bound, and this table builds one per row and split: the bound is the row's own
        // bytes with room for what the client writes back, not the 1 MiB every other test gets.
        val bound = (steps.sumOf { if (it is Step.Peer) it.bytes.remaining() else 0 } + serverHello.size) * 2 + (64 shl 10)
        val rig = Rig(hello = helloOf.getValue(case.id), bound = bound)
        val (_, events) = rig.open(request(methodOf.getValue(case.id), "/", "host" to "h"))
        rig.frames()
        for (step in steps) if (step is Step.Peer && !rig.h.isEnded) rig.h.feed(step.bytes)
        val frames = if (rig.h.isEnded) emptyList() else rig.frames()
        val goAway = rig.goAwayCode(frames)
        val reset = rig.resetCode(frames, 1)
        return when {
            goAway >= 0 -> {
                val verdict = rig.client.verdict(End.WeFinished)
                val end = events.end
                when {
                    verdict !is H2Violation || verdict.code.wire != goAway ->
                        Odd(
                            "GOAWAY ${H2Code.decode(goAway)}, verdict $verdict; $frames",
                        )
                    // A stream the peer had already finished or reset keeps its own end: the connection fails around it.
                    events.ended == 0 -> Odd("GOAWAY ${verdict.code}, the stream never ended")
                    else -> Connection(verdict.code, verdict)
                }
            }
            reset >= 0 -> {
                val end = events.end
                if (end is H2Violation &&
                    end.code.wire == reset
                ) {
                    Stream(end.code, end)
                } else if (reset == H2Code.StreamClosed.wire && end !is H2Violation) {
                    // The exchange had ended (the peer reset or finished it): the reset answers the late frame, §5.1.
                    Stream(H2Code.StreamClosed, H2Violation.Frame.StreamClosed)
                } else {
                    Odd("RST_STREAM ${H2Code.decode(reset)}, the stream ended $end")
                }
            }
            rig.h.isEnded -> Odd("the link ended")
            else -> carriedOn(rig, frames, events)
        }
    }

    private fun carriedOn(
        rig: Rig,
        frames: List<Frame>,
        events: Recorded,
    ): Outcome {
        val settingsAcks = frames.count { it.type == SETTINGS && it.flags and ACK != 0 }
        val pings = frames.filter { it.type == PING && it.flags and ACK != 0 }.map { it.payload.toHex() }
        val probe = ByteArray(8) { 0x70 }
        rig.feed(frame(PING, 0, 0, probe))
        val answered = rig.frames()
        val alive = answered.any { it.type == PING && it.flags and ACK != 0 && it.payload.contentEquals(probe) }
        val head = rig.log.firstOrNull { it.startsWith("s head ") }?.removePrefix("s head ")
        val end = if (events.ended > 0) events.end::class.simpleName else null
        return if (alive && settingsAcks == 0 && pings.isEmpty() && head == null && end == null) {
            Ignored
        } else {
            Carried(settingsAcks, pings, head, end, alive)
        }
    }

    @Test
    fun everyRowIsConsistentWithItsOwnRule() {
        for (row in rows) {
            when (val o = row.outcome) {
                is Connection -> assertEquals(o.code, o.rule.code, row.label)
                is Stream -> assertEquals(o.code, o.rule.code, row.label)
                else -> Unit
            }
        }
    }

    @Test
    fun aConnectionErrorWritesItsGoAwayAndThenEndsTheLink() {
        // h2spec client 5.4.1/1 and 5.4.1/2: an invalid PING gets a GOAWAY first, and the connection is then closed.
        val rig = Rig()
        rig.open(request(Method.Get, "/", "host" to "h"))
        rig.frames()
        rig.feed(frame(PING, 0, 3, ByteArray(8)))
        val frames = rig.frames()
        assertEquals(H2Code.ProtocolError.wire, rig.goAwayCode(frames))
        assertTrue(rig.h.hasRefused, "the machine stops reading once its GOAWAY is out, which is how it closes the link")
    }

    @Test
    fun aStreamErrorLeavesTheOtherStreamsRunning() {
        val rig = Rig()
        val (_, a) = rig.open(request(Method.Get, "/a", "host" to "h"), name = "a")
        val (_, b) = rig.open(request(Method.Get, "/b", "host" to "h"), name = "b")
        rig.frames()
        rig.feed(headers(1, END_STREAM, literal("x", "1")))
        rig.feed(headers(3, END_STREAM, status200))
        assertIs<End.Violated>(a.end)
        assertIs<End.PeerFinished>(b.end)
    }

    @Test
    fun aMalformedBlockStillKeepsTheTableInStep() {
        // RFC 7541 §2.2: the block of a stream that is reset is decoded all the same.
        val rig = Rig()
        val (_, a) = rig.open(request(Method.Get, "/a", "host" to "h"), name = "a")
        val (_, b) = rig.open(request(Method.Get, "/b", "host" to "h"), name = "b")
        // Stream 1: uppercase name (malformed) but it adds x-k: v1 to the table (literal with incremental indexing).
        val block1 = status200 + bytes(0x40, 0x03) + ascii("x-k") + bytes(0x02) + ascii("v1") + literal("X-Up", "1")
        rig.feed(headers(1, END_STREAM, block1))
        // Stream 3 refers to it by index 62.
        rig.feed(headers(3, END_STREAM, status200, bytes(0xBE)))
        assertIs<End.Violated>(a.end)
        assertIs<End.PeerFinished>(b.end)
        assertTrue(rig.log.any { it == "b head 200 [x-k=v1]" }, rig.log.toString())
    }

    @Test
    fun aFieldSectionOverItsBoundFailsTheConnectionAsAnOverrun() {
        val rig =
            Rig(
                settings =
                    H2Settings.Default.withHeadLimits(
                        com.ditchoom.http.HeadLimits.Default
                            .withMaxHeadBytes(64.bytes),
                    ),
            )
        val (_, events) = rig.open(request(Method.Get, "/", "host" to "h"))
        rig.frames()
        rig.feed(headers(1, END_STREAM, status200, literal("x", "y".repeat(100))))
        assertIs<End.Overrun>(events.end)
        assertEquals(H2Code.ProtocolError.wire, rig.goAwayCode(rig.frames()))
    }

    /** Compile test: a caller's `when` over the categories, and over the codes, needs no `else`. */
    private fun what(v: H2Violation): String =
        when (v) {
            is H2Violation.Frame -> "frame"
            is H2Violation.Settings -> "settings"
            is H2Violation.Hpack -> "hpack"
            is H2Violation.Message -> "message"
            is H2Violation.Abuse -> "abuse"
            is H2Violation.Flow ->
                when (v) {
                    H2Violation.Flow.WindowOverflow -> "overflow"
                    H2Violation.Flow.WindowExceeded -> "exceeded"
                    H2Violation.Flow.ZeroWindowIncrement -> "zero"
                }
        }

    @Test
    fun aViolationKeepsItsRuleItsCodeAndItsPlaceInTheSpec() {
        assertEquals("exceeded", what(H2Violation.Flow.WindowExceeded))
        assertEquals(
            "Failure/End/Broke/Violated/Http2/Hpack/Huffman(code=COMPRESSION_ERROR(0x9), spec=RFC 7541 section 5.2, " +
                "at=${H2Frame.Frame}, evidence=Evidence(size=0))",
            H2Violation.Hpack.Huffman.toString(),
        )
        for (wire in 0L..0xdL) assertEquals(wire, H2Code.decode(wire).wire)
    }

    @Test
    fun dataPastTheStreamWindowResetsTheStream() {
        val rig = Rig(settings = H2Settings.Default.withStreamWindow(10.bytes))
        val (_, events) = rig.open(request(Method.Get, "/", "host" to "h"))
        rig.frames()
        rig.feed(headers(1, 0, status200))
        rig.feed(data(1, "x".repeat(11)))
        val end = assertIs<End.Violated>(events.end)
        assertEquals(H2Code.FlowControlError, end.code)
        assertEquals(H2Code.FlowControlError.wire, rig.resetCode(rig.frames(), 1))
    }
}

private fun ByteArray.toHex(): String = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
