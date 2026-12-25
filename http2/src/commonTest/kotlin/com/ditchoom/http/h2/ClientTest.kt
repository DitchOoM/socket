package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.ContentLengthMismatch
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.InvalidSyntax
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.Scheme
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.testkit.ConstantBody
import com.ditchoom.sansio.testkit.MachineHarness
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The client connection over a scripted link: the happy paths of RFC 9113, one rule per test. */
class ClientTest {
    @Test
    fun theConnectionOpensWithThePrefaceSettingsWithoutPushAndALargerConnectionWindow() {
        // §3.4: the preface, then SETTINGS; §8.4: push disabled; §6.9.2: the connection window is raised by WINDOW_UPDATE.
        val client = H2Client(H2Settings.Default, Scheme.Http, BufferFactory.managed())
        val h = MachineHarness(client)
        h.room(1 shl 16)
        val out = h.writtenBytes()
        val head = ByteArray(PREFACE.length) { out[it] }
        assertEquals(PREFACE, head.decodeToString())
        val frames = parseFrames(out)
        assertEquals(listOf(SETTINGS, WINDOW_UPDATE), frames.map { it.type })
        val s = frames[0].payload
        val pairs =
            (0 until s.size / 6).associate { i ->
                (((s[i * 6].toInt() and 0xFF) shl 8) or (s[i * 6 + 1].toInt() and 0xFF)) to
                    frames[0].int(i * 6 + 2)
            }
        assertEquals(0L, pairs[0x2], "SETTINGS_ENABLE_PUSH = 0")
        assertEquals((1L shl 20), pairs[0x4], "SETTINGS_INITIAL_WINDOW_SIZE")
        assertEquals((16L shl 20) - 65_535, frames[1].int(0), "the connection window raised to 16 MiB")
    }

    @Test
    fun theServersSettingsAreAcknowledged() {
        val rig = Rig(hello = ByteArray(0))
        rig.frames()
        rig.feed(settings(0x3 to 10L))
        val frames = rig.frames()
        assertTrue(
            frames.any { it.type == SETTINGS && it.flags == ACK && it.payload.isEmpty() },
            "§6.5.3: SETTINGS are acknowledged: $frames",
        )
    }

    @Test
    fun aGetGoesOutAsOneHeadersFrameThatEndsTheStream() {
        val rig = Rig()
        rig.frames()
        rig.open(request(Method.Get, "/items?page=2", "host" to "example.com", "accept" to "application/json"))
        val frames = rig.frames()
        assertEquals(1, frames.size, "$frames")
        val f = frames[0]
        assertEquals(HEADERS, f.type)
        assertEquals(1, f.stream)
        assertEquals(END_STREAM or END_HEADERS, f.flags)
        assertEquals(
            listOf(
                ":method" to "GET",
                ":scheme" to "http",
                ":authority" to "example.com",
                ":path" to "/items?page=2",
                "accept" to "application/json",
            ),
            rig.blocks.fields(f.payload),
            "§8.3.1: pseudo-fields first, Host becomes :authority",
        )
    }

    @Test
    fun aResponseIsHandedUpHeadPiecesAndAFinishedEnd() {
        val rig = Rig()
        val (_, events) = rig.open(request(Method.Get, "/", "host" to "h"))
        rig.frames()
        rig.feed(headers(1, 0, status200, literal("content-length", "11"), literal("x-a", "1")))
        rig.feed(data(1, "hello "))
        rig.feed(data(1, "world", END_STREAM))
        assertEquals("hello world", events.body.toString())
        assertIs<End.PeerFinished>(events.end)
        assertEquals(listOf("s head 200 [content-length=11, x-a=1]", "s piece hello ", "s piece world"), rig.log.take(3))
        rig.h.assertNothingKept()
    }

    @Test
    fun streamsAreOddAndIncreasing() {
        val rig = Rig()
        val ids = List(3) { rig.open(request(Method.Get, "/$it", "host" to "h"), name = "s$it").first.id }
        assertEquals(listOf(1, 3, 5), ids, "§5.1.1: client streams are odd, each above the last")
    }

    @Test
    fun interimResponsesComeBeforeTheFinalOne() {
        val rig = Rig()
        rig.open(request(Method.Get, "/", "host" to "h"))
        rig.feed(headers(1, 0, status("103"), literal("link", "</a>")))
        rig.feed(headers(1, END_STREAM, bytes(0x89)))
        assertEquals(listOf("s head 103 [link=</a>]", "s head 204 []"), rig.log.take(2))
        assertTrue(rig.log.last().startsWith("s ended Failure/End/ByPeer/PeerFinished"), rig.log.toString())
    }

    @Test
    fun responseTrailersArriveInTheFinishedEnd() {
        val rig = Rig()
        val (_, events) = rig.open(request(Method.Get, "/", "host" to "h"))
        rig.feed(headers(1, 0, status200))
        rig.feed(data(1, "x"))
        rig.feed(headers(1, END_STREAM, literal("grpc-status", "0")))
        assertTrue(rig.log.last().endsWith("trailers=[grpc-status=0]"), rig.log.toString())
        assertIs<End.PeerFinished>(events.end)
    }

    @Test
    fun aPostSendsItsContentAsDataAndItsTrailersAsTheLastHeaders() {
        val rig = Rig()
        rig.frames()
        val content = Scripted(listOf("abc", "defg"), fieldsOf("x-checksum" to "9"))
        rig.open(request(Method.Post, "/upload", "host" to "h", "content-type" to "text/plain"), content)
        val frames = rig.frames()
        assertEquals(listOf(HEADERS, DATA, DATA, HEADERS), frames.map { it.type }, "$frames")
        assertEquals(END_HEADERS, frames[0].flags, "the head does not end the stream")
        assertEquals("abc", frames[1].payload.decodeToString())
        assertEquals("defg", frames[2].payload.decodeToString())
        assertEquals(END_STREAM or END_HEADERS, frames[3].flags)
        rig.blocks.fields(frames[0].payload)
        assertEquals(listOf("x-checksum" to "9"), rig.blocks.fields(frames[3].payload))
        assertTrue(content.finished)
    }

    @Test
    fun contentWithoutTrailersEndsWithAnEmptyDataFrame() {
        val rig = Rig()
        rig.frames()
        rig.open(request(Method.Post, "/", "host" to "h", "content-length" to "2"), Scripted(listOf("ok")))
        val frames = rig.frames()
        assertEquals(listOf(HEADERS, DATA, DATA), frames.map { it.type })
        assertEquals(END_STREAM, frames[2].flags)
        assertEquals(0, frames[2].payload.size)
    }

    @Test
    fun contentPastItsContentLengthIsRefusedAtTheOutletAndEndsOnlyItsStream() {
        val rig = Rig()
        rig.frames()
        val (_, events) = rig.open(request(Method.Post, "/", "host" to "h", "content-length" to "1"), Scripted(listOf("too long")))
        val frames = rig.frames()
        assertEquals(H2Code.InternalError.wire.toLong(), rig.resetCode(frames, 1), "the peer sees this stream reset: $frames")
        assertEquals(-1L, rig.goAwayCode(frames), "the connection is not ended: $frames")
        val threw = assertIs<End.Threw>(events.end)
        assertIs<ContentLengthMismatch>(threw.cause)
    }

    @Test
    fun aContentSourceThatThrowsAfterPartOfTheBodyResetsItsStreamAndNotTheConnection() {
        val rig = Rig()
        rig.frames()
        val bug = IllegalStateException("the upload source failed")
        val (_, cut) = rig.open(request(Method.Post, "/up", "host" to "h"), ThrowsAfter("half", bug), name = "cut")
        val (_, other) =
            rig.open(
                request(Method.Post, "/ok", "host" to "h", "content-length" to "2"),
                Scripted(listOf("ok")),
                name = "other",
            )
        val frames = rig.frames() + rig.frames()
        assertEquals(
            H2Code.InternalError.wire.toLong(),
            rig.resetCode(frames, 1),
            "the peer sees the cut stream reset, never ended: $frames",
        )
        assertTrue(frames.none { it.stream == 1 && it.type == DATA && it.flags and END_STREAM != 0 }, "no END_STREAM follows the cut body")
        assertEquals(-1L, rig.goAwayCode(frames), "the connection is not ended: $frames")
        assertTrue(frames.any { it.stream == 3 && it.type == DATA && it.flags and END_STREAM != 0 }, "the other request goes on: $frames")
        assertSame(bug, assertIs<End.Threw>(cut.end).cause, "the caller gets its own exception")
        assertEquals(1, cut.ended)
        assertEquals(0, other.ended, "the other request has not ended")
    }

    /** Content that offers [piece] once and throws [bug] when asked again. */
    private class ThrowsAfter(
        piece: String,
        private val bug: Throwable,
    ) : MessageContent {
        private val body = ConstantBody(buffer(ascii(piece)))
        private var offered = false

        override fun writeTo(out: ContentOutlet) {
            if (offered) throw bug
            val segments = body.segments()
            if (out.piece(segments) == Put.Taken) offered = true else segments.close()
        }
    }

    @Test
    fun connectionSpecificFieldsAndConnectAreRefusedBeforeAnythingIsSent() {
        val rig = Rig()
        for (field in listOf(
            "connection" to "close",
            "keep-alive" to "5",
            "transfer-encoding" to "chunked",
            "upgrade" to "h2c",
            "te" to "gzip",
        )) {
            assertFailsWith<ConnectionSpecificField>(field.first) {
                rig.client.send(request(Method.Get, "/", field), com.ditchoom.http.MessageContent.None, Recorded(rig.log, "x"))
            }
        }
        rig.client.send(request(Method.Get, "/", "te" to "trailers"), com.ditchoom.http.MessageContent.None, Recorded(rig.log, "ok"))
        assertFailsWith<ConnectNotSupported> {
            rig.client.send(request(Method.Connect, "h:443"), com.ditchoom.http.MessageContent.None, Recorded(rig.log, "x"))
        }
    }

    @Test
    fun theServersStreamLimitMakesSendBusy() {
        val rig = Rig(hello = settings(0x3 to 1L) + settingsAck)
        rig.open(request(Method.Get, "/", "host" to "h"))
        val second = rig.client.send(request(Method.Get, "/", "host" to "h"), com.ditchoom.http.MessageContent.None, Recorded(rig.log, "b"))
        assertEquals(H2Open.Busy, second)
        rig.feed(headers(1, END_STREAM, status200))
        val third = rig.client.send(request(Method.Get, "/", "host" to "h"), com.ditchoom.http.MessageContent.None, Recorded(rig.log, "c"))
        assertEquals(3, third.fold({ it.id }, { -1 }, { -2 }), "a slot frees when its stream closes")
    }

    @Test
    fun sendWaitsForTheServersStreamWindowAndResumesOnWindowUpdate() {
        // §6.9.1: no more DATA than the stream's window; §6.9.2: INITIAL_WINDOW_SIZE sets it.
        val rig = Rig(hello = settings(0x4 to 4L) + settingsAck)
        rig.frames()
        val content = Scripted(listOf("0123456789"))
        rig.open(request(Method.Post, "/", "host" to "h"), content)
        var frames = rig.frames()
        assertEquals(listOf(HEADERS, DATA), frames.map { it.type })
        assertEquals("0123", frames[1].payload.decodeToString())
        rig.feed(frame(WINDOW_UPDATE, 0, 1, int32(3)))
        frames = rig.frames()
        assertEquals(listOf("456"), frames.filter { it.type == DATA }.map { it.payload.decodeToString() })
        rig.feed(frame(WINDOW_UPDATE, 0, 1, int32(100)))
        frames = rig.frames()
        assertEquals(listOf("789", ""), frames.filter { it.type == DATA }.map { it.payload.decodeToString() })
        assertTrue(content.finished)
    }

    @Test
    fun aSettingsChangeMovesEveryOpenStreamsWindow() {
        // §6.9.2: a change of INITIAL_WINDOW_SIZE adjusts every stream's window by the difference.
        val rig = Rig(hello = settings(0x4 to 2L) + settingsAck)
        rig.frames()
        rig.open(request(Method.Post, "/", "host" to "h"), Scripted(listOf("abcdef")))
        assertEquals(listOf("ab"), rig.frames().filter { it.type == DATA }.map { it.payload.decodeToString() })
        rig.feed(settings(0x4 to 6L))
        assertEquals(listOf("cdef", ""), rig.frames().filter { it.type == DATA }.map { it.payload.decodeToString() })
    }

    @Test
    fun theConnectionWindowHoldsEveryStream() {
        val rig = Rig()
        rig.frames()
        val big = "x".repeat(70_000)
        rig.open(request(Method.Post, "/", "host" to "h"), Scripted(listOf(big)))
        val sent = rig.frames().filter { it.type == DATA }.sumOf { it.payload.size }
        assertEquals(65_535, sent, "the connection starts with 65535 octets of credit")
        rig.feed(frame(WINDOW_UPDATE, 0, 1, int32(10_000)))
        assertEquals(0, rig.frames().count { it.type == DATA }, "stream credit alone does not pass the connection's window")
        rig.feed(frame(WINDOW_UPDATE, 0, 0, int32(10_000)))
        assertEquals(70_000 - 65_535, rig.frames().filter { it.type == DATA }.sumOf { it.payload.size })
    }

    @Test
    fun contentThisSideReadsIsCreditedBackWithWindowUpdates() {
        val rig = Rig(settings = H2Settings.Default.withStreamWindow(100.bytes))
        rig.open(request(Method.Get, "/", "host" to "h"))
        rig.frames()
        rig.feed(headers(1, 0, status200))
        rig.feed(data(1, "y".repeat(60)))
        val frames = rig.frames()
        val update = frames.single { it.type == WINDOW_UPDATE && it.stream == 1 }
        assertEquals(60L, update.int(0))
    }

    @Test
    fun aPingIsAnsweredWithTheSamePayload() {
        val rig = Rig()
        rig.frames()
        rig.feed(frame(PING, 0, 0, bytes(1, 2, 3, 4, 5, 6, 7, 8)))
        val pong = rig.frames().single()
        assertEquals(PING, pong.type)
        assertEquals(ACK, pong.flags)
        assertTrue(pong.payload.contentEquals(bytes(1, 2, 3, 4, 5, 6, 7, 8)))
    }

    @Test
    fun aProbeIsAPingWhoseAckClearsIt() {
        val rig = Rig()
        rig.frames()
        rig.h.probe()
        val ping = parseFrames(rig.h.writtenBytes()).single()
        assertEquals(PING, ping.type)
        assertEquals(0, ping.flags)
        rig.feed(frame(PING, ACK, 0, ping.payload))
        rig.h.advance(H2Settings.Default.pingWait.inWholeNanoseconds * 2)
        assertTrue(!rig.h.isEnded, "the answered probe set no deadline")
    }

    @Test
    fun anUnansweredProbeFailsTheConnectionAtItsDeadline() {
        val rig = Rig()
        rig.frames()
        rig.h.probe()
        rig.h.advance(H2Settings.Default.pingWait.inWholeNanoseconds + 1)
        assertTrue(rig.h.isEnded)
        val verdict = rig.client.verdict(End.WeFinished)
        assertEquals(com.ditchoom.outcome.LossKind.KeepAliveUnanswered, assertIs<End.Lost>(verdict).why)
    }

    @Test
    fun settingsThatAreNeverAnsweredFailTheConnection() {
        // §6.5.3: SETTINGS_TIMEOUT.
        val rig = Rig(hello = ByteArray(0))
        rig.frames()
        rig.h.advance(H2Settings.Default.settingsWait.inWholeNanoseconds + 1)
        assertTrue(rig.h.isEnded)
        assertEquals(com.ditchoom.outcome.LossKind.HandshakeUnanswered, assertIs<End.Lost>(rig.client.verdict(End.WeFinished)).why)
    }

    @Test
    fun aHeaderBlockAcrossContinuationFramesIsOneHead() {
        val rig = Rig()
        rig.open(request(Method.Get, "/", "host" to "h"))
        val block = status200 + literal("x-long", "v".repeat(40))
        rig.feed(frame(HEADERS, END_STREAM, 1, block.copyOfRange(0, 5)))
        rig.feed(frame(CONTINUATION, 0, 1, block.copyOfRange(5, 20)))
        rig.feed(frame(CONTINUATION, END_HEADERS, 1, block.copyOfRange(20, block.size)))
        assertTrue(rig.log[0].startsWith("s head 200 [x-long=vvvv"), rig.log.toString())
        assertTrue(rig.log[1].startsWith("s ended Failure/End/ByPeer/PeerFinished"), rig.log.toString())
    }

    // A raw value after a Huffman one, in a block the client gathered across CONTINUATION frames: Content-Length is
    // checked from where the decoder put the value. It goes red if values are read in place from the block while the
    // check reads the arena (tried on a6/hpack-bulk-tried).
    @Test
    fun aContentLengthAfterAHuffmanValueAcrossContinuationsIsChecked() {
        val rig = Rig()
        val (_, events) = rig.open(request(Method.Get, "/", "host" to "h"))
        // x-h: "www" Huffman-coded (0x40 = with indexing, new name), then content-length raw, never indexed.
        val huffman = bytes(0x40, 3) + ascii("x-h") + bytes(0x80 or 3, 0xF1, 0xE3, 0xC7)
        val block = status200 + huffman + bytes(0x10, 14) + ascii("content-length") + bytes(1) + ascii("5")
        rig.feed(frame(HEADERS, 0, 1, block.copyOfRange(0, 4)))
        rig.feed(frame(CONTINUATION, END_HEADERS, 1, block.copyOfRange(4, block.size)))
        rig.feed(data(1, "hello", END_STREAM))
        assertEquals("s head 200 [x-h=www, content-length=5]", rig.log[0], rig.log.toString())
        assertEquals("hello", events.body.toString())
        assertIs<End.PeerFinished>(events.end)
    }

    @Test
    fun paddingAndPriorityAreReadPast() {
        val rig = Rig()
        rig.open(request(Method.Get, "/", "host" to "h"))
        // HEADERS padded (2) with the deprecated priority block (5 octets), then DATA padded (3).
        rig.feed(frame(HEADERS, PADDED or PRIORITY_FLAG or END_HEADERS, 1, bytes(2) + bytes(0, 0, 0, 0, 16) + status200 + bytes(0, 0)))
        rig.feed(frame(DATA, PADDED or END_STREAM, 1, bytes(3) + ascii("abc") + bytes(0, 0, 0)))
        rig.feed(frame(PRIORITY, 0, 1, bytes(0, 0, 0, 0, 16)))
        assertEquals(listOf("s head 200 []", "s piece abc"), rig.log.take(2))
        assertTrue(rig.log[2].startsWith("s ended Failure/End/ByPeer/PeerFinished"))
    }

    @Test
    fun theServersResetEndsTheExchangeWithItsCode() {
        val rig = Rig()
        val (_, events) = rig.open(request(Method.Get, "/", "host" to "h"))
        rig.feed(frame(RST_STREAM, 0, 1, int32(0x8)))
        val end = assertIs<End.PeerReset>(events.end)
        assertEquals(H2Code.Cancel, end.code)
    }

    @Test
    fun anUnknownErrorCodeIsUnrecognizedNotLost() {
        val rig = Rig()
        val (_, events) = rig.open(request(Method.Get, "/", "host" to "h"))
        rig.feed(frame(RST_STREAM, 0, 1, int32(0x42)))
        val code = assertIs<End.PeerReset>(events.end).code
        assertEquals(0x42L, assertIs<H2Code.Unknown>(code).wire)
    }

    @Test
    fun cancelSendsRstStreamCancel() {
        val rig = Rig()
        val (stream, events) = rig.open(request(Method.Get, "/", "host" to "h"))
        rig.frames()
        rig.client.cancel(stream)
        val end = assertIs<End.WeReset>(events.end)
        assertEquals(H2Code.Cancel, end.code)
        val frames = rig.frames()
        assertEquals(0x8L, rig.resetCode(frames, 1))
    }

    @Test
    fun closeSendsGoAwayAndFinishesOnceTheStreamsEnd() {
        val rig = Rig()
        rig.open(request(Method.Get, "/", "host" to "h"))
        rig.frames()
        rig.client.close()
        val frames = rig.frames()
        assertEquals(0L, rig.goAwayCode(frames), "GOAWAY(NO_ERROR)")
        assertEquals(
            H2Open.Closed,
            rig.client.send(request(Method.Get, "/", "host" to "h"), com.ditchoom.http.MessageContent.None, Recorded(rig.log, "late")),
        )
        rig.feed(headers(1, END_STREAM, status200))
        rig.h.flush()
        assertTrue(rig.h.writtenHex().endsWith("|Finished|"), "the link is finished once the last stream ended")
        // A link that cannot half-close (TCP here), or a server that keeps it open, is let go after closeWait.
        rig.h.advance(H2Settings.Default.closeWait.inWholeNanoseconds - 1)
        assertTrue(!rig.h.isEnded)
        rig.h.advance(1)
        assertTrue(rig.h.isEnded)
        assertIs<End.WeFinished>(rig.client.verdict(End.WeReset(com.ditchoom.outcome.EndCode.None)), "closed in order")
    }

    @Test
    fun aHeadResponseHasNoContentWhateverItsContentLength() {
        val rig = Rig()
        rig.open(request(Method.Head, "/", "host" to "h"))
        rig.feed(headers(1, END_STREAM, status200, literal("content-length", "1000")))
        assertTrue(rig.log.last().startsWith("s ended Failure/End/ByPeer/PeerFinished"), rig.log.toString())
    }

    @Test
    fun aTargetInAbsoluteFormCarriesItsOwnSchemeAndAuthority() {
        val rig = Rig()
        rig.frames()
        rig.open(request(Method.Get, "https://example.org:8443/a/b?c"))
        val f = rig.frames().single()
        assertEquals(
            listOf(":method" to "GET", ":scheme" to "https", ":authority" to "example.org:8443", ":path" to "/a/b?c"),
            rig.blocks.fields(f.payload),
        )
    }

    @Test
    fun theAuthorityOfAnAbsoluteTargetEndsWhereItsPathOrQueryBegins() {
        val rig = Rig()
        rig.frames()
        rig.open(request(Method.Get, "http://example.org?x=/"))
        val f = rig.frames().single()
        assertEquals(
            listOf(":method" to "GET", ":scheme" to "http", ":authority" to "example.org", ":path" to "/?x=/"),
            rig.blocks.fields(f.payload),
        )
    }

    // RFC 9113 section 8.3.1: an OPTIONS for a URL with no path asks for the server as a whole, `*`; any other empty path is `/`.
    @Test
    fun anOptionsForAUrlWithNoPathSendsAnAsterisk() {
        val rig = Rig()
        rig.frames()
        rig.open(request(Method.Options, "http://example.org"))
        rig.open(request(Method.Options, "http://example.org/"), name = "b")
        rig.open(request(Method.Get, "http://example.org"), name = "c")
        val sent =
            rig.frames().map {
                rig.blocks
                    .fields(it.payload)
                    .single { f -> f.first == ":path" }
                    .second
            }
        assertEquals(listOf("*", "/", "/"), sent)
    }

    // RFC 3986 section 3.2.3: a colon with no port names none.
    @Test
    fun anEmptyPortOfAnAbsoluteTargetIsNotSent() {
        val rig = Rig()
        rig.frames()
        rig.open(request(Method.Get, "http://example.org:/x"))
        assertEquals(
            listOf(":method" to "GET", ":scheme" to "http", ":authority" to "example.org", ":path" to "/x"),
            rig.blocks.fields(rig.frames().single().payload),
        )
    }

    @Test
    fun aHostThatIsNoAuthorityOrASecondOneIsNotSent() {
        val rig = Rig()
        rig.frames()
        for (host in listOf("u@h", "h?x", "0x7f.1", "h:99999")) {
            assertFailsWith<InvalidSyntax>(host) { rig.open(request(Method.Get, "/", "host" to host)) }
        }
        assertFailsWith<InvalidSyntax> { rig.open(request(Method.Get, "/", "host" to "h", "host" to "h")) }
        assertTrue(rig.frames().isEmpty())
    }

    @Test
    fun repeatedFieldsAreIndexedAndTheSecondHeadIsSmaller() {
        val rig = Rig()
        rig.frames()
        val head = request(Method.Get, "/", "host" to "api.example.com", "user-agent" to "socket/5", "x-request-id" to "7f3c")
        rig.open(head, name = "a")
        val first = rig.frames().single()
        rig.open(head, name = "b")
        val second = rig.frames().single()
        assertTrue(second.payload.size < first.payload.size / 2, "first ${first.payload.size} B, second ${second.payload.size} B")
        assertEquals(rig.blocks.fields(first.payload), rig.blocks.fields(second.payload))
    }

    @Test
    fun authorizationIsNeverIndexed() {
        val rig = Rig()
        rig.frames()
        rig.open(request(Method.Get, "/", "host" to "h", "authorization" to "Bearer abc"))
        val block = rig.frames().single().payload
        // RFC 7541 §6.2.3: never indexed literal, static name 23 (authorization) = 0x1f 0x08.
        val at = (0 until block.size - 1).firstOrNull { block[it] == 0x1f.toByte() && block[it + 1] == 0x08.toByte() }
        assertTrue(at != null, "authorization went as a never-indexed literal")
    }
}
