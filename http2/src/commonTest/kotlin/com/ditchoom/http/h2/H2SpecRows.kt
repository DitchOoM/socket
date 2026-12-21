// Third-party notice: THIRD_PARTY_NOTICES/h2spec.md
package com.ditchoom.http.h2

import com.ditchoom.http.Method

// The rows h2spec's client run names (and a few the server run names that have a client twin), with h2spec's own bytes where it
// sends a frame (its stream ids are ours: the request is stream 1). A case the table already had as a rule row maps to that row
// in the ledger (H2SpecLedgerTest); the rows here are the ones no earlier row stood for.

private val zeros8 = ByteArray(8)
private val ping0: ByteArray = frame(PING, 0, 0, zeros8)
private val pingAck0 = "0000000000000000"
private val rstCancel: ByteArray = frame(RST_STREAM, 0, 1, int32(8))
private val dummyX = literal("x", "1")
private val dummyY = literal("y", "2")

private fun protocolConnection(rule: H2Violation) = Connection(H2Code.ProtocolError, rule)

private val streamClosed = Connection(H2Code.StreamClosed, H2Violation.Frame.StreamClosed)
private val streamClosedReset = Stream(H2Code.StreamClosed, H2Violation.Frame.StreamClosed)
private val idleConnection = protocolConnection(H2Violation.Frame.IdleStream)
private val continuationExpected = protocolConnection(H2Violation.Frame.ExpectedContinuation)

internal val h2specRows: List<Row> =
    listOf(
        // 1 / 3.5: the server's preface, at every split
        Row(client("1", 1), serverHello, Carried(settingsAcks = 1), hello = ByteArray(0)),
        // 4.1: unknown type, undefined flags and the reserved bit are ignored, and the connection still works
        Row(client("4.1", 1), frame(0x16, 0, 0, zeros8) + ping0, Carried(pings = listOf(pingAck0))),
        Row(client("4.1", 2), frame(PING, 0x16, 0, zeros8), Carried(pings = listOf(pingAck0))),
        Row(client("4.1", 3), bytes(0, 0, 8, PING, 0x16, 0x80, 0, 0, 0) + zeros8, Carried(pings = listOf(pingAck0))),
        Row(client("5.5", 1), frame(0xFF, 0, 0, zeros8) + ping0, Carried(pings = listOf(pingAck0))),
        // 4.2: 2^14 octets is accepted; a larger HEADERS is a connection error
        Row(
            client("4.2", 1),
            headers(1, 0, status200) + frame(DATA, END_STREAM, 1, ByteArray(16_384)) + ping0,
            Carried(pings = listOf(pingAck0), head = "200 []", end = "PeerFinished"),
        ),
        Row(
            client("4.2", 3),
            frame(HEADERS, END_STREAM or END_HEADERS, 1, ByteArray(16_385)),
            Connection(H2Code.FrameSizeError, H2Violation.Frame.FrameTooLarge),
        ),
        // 4.3: a header block that does not decode (a literal with indexing, then nothing) fails the connection
        Row(
            client("4.3", 1),
            frame(HEADERS, END_STREAM or END_HEADERS, 1, bytes(0x40)),
            Connection(H2Code.CompressionError, H2Violation.Hpack.Truncated),
        ),
        // 5.1.1: a HEADERS on a stream this side never opened
        Row(client("5.1.1", 1), headers(101, END_STREAM, status200), idleConnection),
        // 5.1: idle
        Row(client("5.1", 1), frame(DATA, 0, 2, ascii("test")), idleConnection),
        Row(client("5.1", 2), frame(RST_STREAM, 0, 2, int32(8)), idleConnection),
        Row(client("5.1", 3), frame(WINDOW_UPDATE, 0, 2, int32(100)), idleConnection),
        Row(client("5.1", 4), frame(CONTINUATION, END_HEADERS, 2, status200), continuationExpected),
        // 5.1: closed by a RST_STREAM the server sent
        Row(
            client("5.1", 5),
            headers(1, 0, status200) + rstCancel + data(1, "test", END_STREAM),
            streamClosedReset,
        ),
        Row(
            client("5.1", 6),
            headers(1, 0, status200) + rstCancel + headers(1, END_STREAM, status200),
            streamClosedReset,
        ),
        Row(
            client("5.1", 7),
            headers(1, 0, status200) + rstCancel + frame(CONTINUATION, END_HEADERS, 1, dummyX),
            continuationExpected,
        ),
        // 5.1: closed, both sides ended
        Row(
            client("5.1", 8),
            headers(1, END_STREAM, status200) + data(1, "test", END_STREAM),
            streamClosed,
        ),
        Row(
            client("5.1", 9),
            headers(1, END_STREAM, status200) + headers(1, END_STREAM, status200),
            streamClosed,
        ),
        Row(
            client("5.1", 10),
            headers(1, END_STREAM, status200) + frame(CONTINUATION, END_HEADERS, 1, dummyX),
            continuationExpected,
        ),
        // 5.4.1: an invalid PING (on a stream) fails the connection with a GOAWAY
        Row(client("5.4.1", 1), frame(PING, 0, 3, zeros8), protocolConnection(H2Violation.Frame.WrongStreamZero)),
        Row(client("5.4.1", 2), frame(PING, 0, 3, zeros8), protocolConnection(H2Violation.Frame.WrongStreamZero)),
        // 6.10: CONTINUATION
        Row(
            client("6.10", 1),
            frame(HEADERS, END_STREAM, 1, status200) + frame(CONTINUATION, 0, 1, dummyX) + frame(CONTINUATION, END_HEADERS, 1, dummyY) +
                ping0,
            Carried(pings = listOf(pingAck0), head = "200 [x=1, y=2]", end = "PeerFinished"),
        ),
        Row(
            client("6.10", 2),
            frame(HEADERS, 0, 1, status200) + frame(CONTINUATION, 0, 1, dummyX) + data(1, "test", END_STREAM),
            continuationExpected,
        ),
        Row(
            client("6.10", 3),
            frame(HEADERS, END_STREAM, 1, status200) + frame(CONTINUATION, END_HEADERS, 0, dummyX),
            continuationExpected,
        ),
        Row(client("6.10", 4), headers(1, END_STREAM, status200) + frame(CONTINUATION, END_HEADERS, 1, dummyX), continuationExpected),
        Row(
            client("6.10", 5),
            frame(HEADERS, END_STREAM, 1, status200) + frame(CONTINUATION, END_HEADERS, 1, dummyX) +
                frame(CONTINUATION, END_HEADERS, 1, dummyY),
            continuationExpected,
        ),
        Row(
            client("6.10", 6),
            frame(HEADERS, 0, 1, status200) + data(1, "test") + frame(CONTINUATION, 0, 1, dummyX) +
                frame(CONTINUATION, END_HEADERS, 0, dummyY),
            continuationExpected,
        ),
        // 6.1: DATA once the stream is closed
        Row(
            client("6.1", 2),
            headers(1, END_STREAM, status200) + data(1, "test", END_STREAM),
            streamClosed,
        ),
        // 6.2: HEADERS (no END_HEADERS) then PRIORITY
        Row(
            client("6.2", 1),
            frame(HEADERS, 0, 1, status200) + frame(PRIORITY, 0, 1, bytes(0, 0, 0, 0, 255)) + frame(CONTINUATION, END_HEADERS, 1, dummyX),
            continuationExpected,
        ),
        // 6.5.3: a SETTINGS without ACK is acknowledged
        Row(client("6.5.3", 1), settings(0x3 to 100L), Carried(settingsAcks = 1)),
        // 6.7: PING is answered with its payload; a PING ACK is not answered
        Row(client("6.7", 1), frame(PING, 0, 0, bytes(1, 2, 3, 4, 5, 6, 7, 8)), Carried(pings = listOf("0102030405060708"))),
        Row(
            client("6.7", 2),
            frame(PING, ACK, 0, bytes(9, 9, 9, 9, 9, 9, 9, 9)) + frame(PING, 0, 0, bytes(1, 2, 3, 4, 5, 6, 7, 8)),
            Carried(pings = listOf("0102030405060708")),
        ),
        // 6.9.1: the window that passes 2^31-1
        Row(
            client("6.9.1", 1),
            frame(WINDOW_UPDATE, 0, 0, int32(2147483647)) + frame(WINDOW_UPDATE, 0, 0, int32(2147483647)),
            Connection(H2Code.FlowControlError, H2Violation.Flow.WindowOverflow),
        ),
        Row(
            client("6.9.1", 2),
            frame(WINDOW_UPDATE, 0, 1, int32(2147483647)) + frame(WINDOW_UPDATE, 0, 1, int32(2147483647)),
            Stream(H2Code.FlowControlError, H2Violation.Flow.WindowOverflow),
        ),
    )

private val okHead = "200 []"
private val done = "PeerFinished"
private val priority5 = bytes(0, 0, 0, 0, 255)

private fun rawString(text: String): ByteArray = bytes(text.length) + ascii(text)

// RFC 7541 appendix C.4.1 and C.4.3: Huffman-coded "www.example.com", "custom-key" and "custom-value", with their length octets (H bit set).
private val huffmanWww: ByteArray = bytes(0x8C, 0xF1, 0xE3, 0xC2, 0xE5, 0xF2, 0x3A, 0x6B, 0xA0, 0xAB, 0x90, 0xF4, 0xFF)
private val huffmanCustomKey: ByteArray = bytes(0x88, 0x25, 0xA8, 0x49, 0xE9, 0x5B, 0xA9, 0x7D, 0x7F)
private val huffmanCustomValue: ByteArray = bytes(0x89, 0x25, 0xA8, 0x49, 0xE9, 0x5B, 0xB8, 0xE8, 0xB4, 0xBF)

// The rows the server run names that a client has the twin of: what the client does with the bytes a server's request-side
// rule is about (an own rule row where h2spec has no client case), and with every kind of valid frame h2spec's generic group sends.
internal val h2specTwinRows: List<Row> =
    listOf(
        // 4.3 / 5.5: a header block is contiguous
        Row(
            "6.10 PRIORITY inside a header block",
            frame(HEADERS, 0, 1, status200) + frame(PRIORITY, 0, 1, priority5),
            continuationExpected,
        ),
        Row(
            "6.10 HEADERS of another stream inside a header block",
            frame(HEADERS, 0, 1, status200) + headers(3, END_STREAM, status200),
            continuationExpected,
        ),
        Row(
            "4.3 an unknown frame inside a header block",
            frame(HEADERS, 0, 1, status200) + frame(0x16, 0, 1, zeros8),
            continuationExpected,
        ),
        // 5.3.1: a stream that depends on itself (priority is read and ignored)
        Row("6.3 PRIORITY depending on its own stream is ignored", frame(PRIORITY, 0, 1, int32(1) + bytes(255)), Ignored),
        Row(
            "6.2 HEADERS with a priority depending on its own stream",
            frame(HEADERS, END_STREAM or END_HEADERS or PRIORITY_FLAG, 1, int32(1) + bytes(255) + status200),
            Carried(head = okHead, end = done),
        ),
        Row("6.5.2 ENABLE_PUSH = 2", settings(0x2 to 2L), Connection(H2Code.ProtocolError, H2Violation.Settings.SettingValue)),
        Row(
            "8.2.1 an unknown pseudo-field",
            headers(1, END_STREAM, status200, literal(":foo", "1")),
            Stream(H2Code.ProtocolError, H2Violation.Message.MalformedFields),
        ),
        Row(
            "8.1.1 content shorter than content-length over two DATA frames",
            headers(1, 0, status200, literal("content-length", "5")) + data(1, "ab") + data(1, "cd", END_STREAM),
            Stream(H2Code.ProtocolError, H2Violation.Message.ContentLength),
        ),
        Row(
            "7541 2.3.3 a literal with an index past both tables",
            headers(1, END_STREAM, status200, bytes(0x7F, 0x89, 0x01, 0x01, 0x78)),
            Connection(H2Code.CompressionError, H2Violation.Hpack.Index),
        ),
        // 7: unknown error codes are read as themselves
        Row("7 RST_STREAM with an unknown error code", frame(RST_STREAM, 0, 1, int32(0xFF)), Carried(end = "PeerReset")),
        Row("7 GOAWAY with an unknown error code", frame(GOAWAY, 0, 0, int32(0) + int32(0xFF)), Carried(end = "PeerReset", alive = false)),
        // generic 2: frames on a stream the server has finished
        Row(generic("2", 1), frame(PRIORITY, 0, 5, priority5), Ignored),
        Row(
            generic("2", 2),
            headers(1, END_STREAM, status200) + frame(WINDOW_UPDATE, 0, 1, int32(100)),
            Carried(head = okHead, end = done),
        ),
        Row(generic("2", 3), headers(1, END_STREAM, status200) + frame(PRIORITY, 0, 1, priority5), Carried(head = okHead, end = done)),
        Row(generic("2", 4), headers(1, END_STREAM, status200) + frame(RST_STREAM, 0, 1, int32(8)), Carried(head = okHead, end = done)),
        Row(generic("2", 5), headers(1, END_STREAM, status200) + frame(PRIORITY, 0, 1, priority5), Carried(head = okHead, end = done)),
        // generic 3: every frame type a valid server sends
        Row(generic("3.1", 1), headers(1, 0, status200) + data(1, "test", END_STREAM), Carried(head = okHead, end = done)),
        Row(
            generic("3.1", 2),
            headers(1, 0, status200) + data(1, "test") + data(1, "test", END_STREAM),
            Carried(head = okHead, end = done),
        ),
        Row(
            generic("3.1", 3),
            headers(1, 0, status200) + frame(DATA, PADDED or END_STREAM, 1, bytes(5) + ascii("test") + ByteArray(5)),
            Carried(head = okHead, end = done),
        ),
        Row(generic("3.2", 1), headers(1, END_STREAM, status200), Carried(head = okHead, end = done)),
        Row(
            generic("3.2", 2),
            frame(HEADERS, PADDED or END_HEADERS or END_STREAM, 1, bytes(5) + status200 + ByteArray(5)),
            Carried(head = okHead, end = done),
        ),
        Row(
            generic("3.2", 3),
            frame(HEADERS, PRIORITY_FLAG or END_HEADERS or END_STREAM, 1, int32(0) + bytes(255) + status200),
            Carried(head = okHead, end = done),
        ),
        Row(generic("3.3", 1), frame(PRIORITY, 0, 1, bytes(0, 0, 0, 0, 0)), Ignored),
        Row(generic("3.3", 2), frame(PRIORITY, 0, 1, bytes(0, 0, 0, 0, 255)), Ignored),
        Row(generic("3.3", 3), frame(PRIORITY, 0, 1, int32(3) + bytes(10)), Ignored),
        Row(generic("3.3", 4), frame(PRIORITY, 0, 1, int32(0x8000_0003L) + bytes(10)), Ignored),
        Row(generic("3.3", 5), frame(PRIORITY, 0, 5, priority5) + headers(1, END_STREAM, status200), Carried(head = okHead, end = done)),
        Row(generic("3.4", 1), frame(RST_STREAM, 0, 1, int32(8)), Carried(end = "PeerReset")),
        Row(generic("3.5", 1), settings(), Carried(settingsAcks = 1)),
        Row(generic("3.7", 1), frame(PING, 0, 0, zeros8), Carried(pings = listOf(pingAck0))),
        Row(generic("3.8", 1), frame(GOAWAY, 0, 0, int32(1) + int32(0)), Ignored),
        Row(generic("3.9", 1), frame(WINDOW_UPDATE, 0, 0, int32(100)), Ignored),
        Row(generic("3.9", 2), frame(WINDOW_UPDATE, 0, 1, int32(100)), Ignored),
        Row(
            generic("3.10", 1),
            frame(HEADERS, END_STREAM, 1, status200) + frame(CONTINUATION, END_HEADERS, 1, dummyX),
            Carried(head = "200 [x=1]", end = done),
        ),
        Row(
            generic("3.10", 2),
            frame(HEADERS, END_STREAM, 1, status200) + frame(CONTINUATION, 0, 1, dummyX) + frame(CONTINUATION, END_HEADERS, 1, dummyY),
            Carried(head = "200 [x=1, y=2]", end = done),
        ),
        // generic 4: whole exchanges, by method
        Row(generic("4", 1), headers(1, 0, status200) + data(1, "ok", END_STREAM), Carried(head = okHead, end = done)),
        Row(
            generic("4", 2),
            headers(1, END_STREAM, status200, literal("content-length", "5")),
            Carried(head = "200 [content-length=5]", end = done),
            method = Method.Head,
        ),
        Row(
            generic("4", 3),
            headers(1, 0, status200) + data(1, "ok", END_STREAM),
            Carried(head = okHead, end = done),
            method = Method.Post,
        ),
        Row(
            generic("4", 4),
            headers(1, 0, status200) + data(1, "ok") + headers(1, END_STREAM, literal("x", "1")),
            Carried(head = okHead, end = done),
            method = Method.Post,
        ),
        // generic 5: every representation of RFC 7541 §6, in a response (Huffman strings are RFC 7541 appendix C.4.3's)
        Row(generic("5", 1), headers(1, END_STREAM, status200), Carried(head = okHead, end = done)),
        Row(
            generic("5", 2),
            headers(1, END_STREAM, status200, bytes(0x76, 3) + ascii("abc")),
            Carried(head = "200 [server=abc]", end = done),
        ),
        Row(
            generic("5", 3),
            headers(1, END_STREAM, status200, bytes(0x76) + huffmanWww),
            Carried(head = "200 [server=www.example.com]", end = done),
        ),
        Row(
            generic("5", 4),
            headers(1, END_STREAM, status200, bytes(0x40) + rawString("x-k") + rawString("v")),
            Carried(head = "200 [x-k=v]", end = done),
        ),
        Row(
            generic("5", 5),
            headers(1, END_STREAM, status200, bytes(0x40) + huffmanCustomKey + huffmanCustomValue),
            Carried(head = "200 [custom-key=custom-value]", end = done),
        ),
        Row(
            generic("5", 6),
            headers(1, END_STREAM, status200, bytes(0x0F, 0x27, 3) + ascii("abc")),
            Carried(head = "200 [server=abc]", end = done),
        ),
        Row(
            generic("5", 7),
            headers(1, END_STREAM, status200, bytes(0x0F, 0x27) + huffmanWww),
            Carried(head = "200 [server=www.example.com]", end = done),
        ),
        Row(
            generic("5", 8),
            headers(1, END_STREAM, status200, bytes(0x00) + rawString("x-k") + rawString("v")),
            Carried(head = "200 [x-k=v]", end = done),
        ),
        Row(
            generic("5", 9),
            headers(1, END_STREAM, status200, bytes(0x00) + huffmanCustomKey + huffmanCustomValue),
            Carried(head = "200 [custom-key=custom-value]", end = done),
        ),
        Row(
            generic("5", 10),
            headers(1, END_STREAM, status200, bytes(0x1F, 0x27, 3) + ascii("abc")),
            Carried(head = "200 [server=abc]", end = done),
        ),
        Row(
            generic("5", 11),
            headers(1, END_STREAM, status200, bytes(0x1F, 0x27) + huffmanWww),
            Carried(head = "200 [server=www.example.com]", end = done),
        ),
        Row(
            generic("5", 12),
            headers(1, END_STREAM, status200, bytes(0x10) + rawString("x-k") + rawString("v")),
            Carried(head = "200 [x-k=v]", end = done),
        ),
        Row(
            generic("5", 13),
            headers(1, END_STREAM, status200, bytes(0x10) + huffmanCustomKey + huffmanCustomValue),
            Carried(head = "200 [custom-key=custom-value]", end = done),
        ),
        Row(generic("5", 14), headers(1, END_STREAM, bytes(0x3F, 0xE1, 0x1F) + status200), Carried(head = okHead, end = done)),
        Row(generic("5", 15), headers(1, END_STREAM, bytes(0x20, 0x3F, 0xE1, 0x1F) + status200), Carried(head = okHead, end = done)),
    )
