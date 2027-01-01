package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.ProtocolName
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Scheme
import com.ditchoom.http.Status
import com.ditchoom.http.server.HttpServerOptions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Named rules of RFC 9113 and RFC 8441 as the server reads and writes them, one behaviour per test. */
internal class ServerTest {
    private fun statuses(rig: ServerRig): List<String> {
        val out = ArrayList<String>()
        for ((s, f) in rig.heads(rig.frames())) {
            out.add("$s:" + (f.firstOrNull { it.first == ":status" }?.second ?: "-"))
        }
        return out
    }

    @Test
    fun serverSettingsLeadWithTheConcurrencyLimitAndSayNothingOfConnectByDefault() {
        val rig = ServerRig(hello = ByteArray(0))
        val settings = rig.frames().first { it.type == SETTINGS && it.flags and ACK == 0 }
        assertEquals(0x3, (settings.payload[0].toInt() shl 8) or settings.payload[1].toInt(), "RFC 9113 §6.5.2 the first setting")
        val ids =
            (0 until settings.payload.size step 6).map {
                (settings.payload[it].toInt() shl 8) or
                    (settings.payload[it + 1].toInt() and 0xFF)
            }
        assertTrue(0x8 !in ids, "SETTINGS_ENABLE_CONNECT_PROTOCOL is not advertised until extended CONNECT is on")
        assertTrue(
            0x2 !in ids ||
                settings.payload
                    .toList()
                    .chunked(6)
                    .first { it[1].toInt() == 2 }
                    .last()
                    .toInt() == 0,
            "no push",
        )
    }

    @Test
    fun enableConnectProtocolIsAdvertisedWhenExtendedConnectIsOn() {
        val rig = ServerRig(settings = H2ServerSettings.Default.withExtendedConnect(ExtendedConnectUse.On), hello = ByteArray(0))
        val settings = rig.frames().first { it.type == SETTINGS && it.flags and ACK == 0 }
        val chunks = settings.payload.toList().chunked(6)
        val connect = chunks.firstOrNull { it[1].toInt() == 0x8 }
        assertTrue(connect != null && connect.last().toInt() == 1, "RFC 8441 §3: SETTINGS_ENABLE_CONNECT_PROTOCOL = 1")
    }

    @Test
    fun protocolPseudoFieldIsMalformedWhileExtendedConnectIsOff() {
        val rig = ServerRig()
        val block = bytes(0x02, 7) + ascii("CONNECT") + bytes(0x86, 0x84) + literal(":protocol", "websocket") + bytes(0x01, 1) + ascii("h")
        rig.feed(headers(1, END_HEADERS or END_STREAM, block))
        assertEquals(H2Code.ProtocolError.wire, rig.resetCode(rig.frames(), 1), "RFC 8441 §4: :protocol needs the setting")
        assertTrue(rig.log.isEmpty(), "the handler never sees it")
    }

    @Test
    fun extendedConnectIsHandedToTheHandlerWhenOn() {
        val rig = ServerRig(settings = H2ServerSettings.Default.withExtendedConnect(ExtendedConnectUse.On))
        val block = method("CONNECT") + bytes(0x86, 0x84) + literal(":protocol", "websocket") + bytes(0x01, 1) + ascii("h")
        rig.feed(headers(1, END_HEADERS, block))
        assertEquals(listOf("request 1 CONNECT /"), rig.log)
        assertEquals(H2Answer.Taken, rig.server.respond(H2Stream(1), responseHead(), Once("")))
    }

    @Test
    fun aTunnelWhoseResponseEndedFirstStaysOpenForTheRequestInsteadOfBeingResetWithNoError() {
        val rig = ServerRig(settings = H2ServerSettings.Default.withExtendedConnect(ExtendedConnectUse.On), respond = Respond.With("done"))
        val block = method("CONNECT") + bytes(0x86, 0x84) + literal(":protocol", "websocket") + bytes(0x01, 1) + ascii("h")
        rig.feed(headers(1, END_HEADERS, block))
        val first = rig.frames()
        assertEquals(listOf("1:200"), heads(rig, first))
        // RFC 9113 section 8.5: each direction of a tunnel ends alone; section 8.1's RST_STREAM(NO_ERROR) is for a request that is not a tunnel.
        assertEquals(-1L, rig.resetCode(first, 1), "the request of a tunnel is not stopped when the response ended")
        rig.feed(data(1, "late"))
        assertTrue(rig.log.none { it.startsWith("ended") }, "the exchange is over only when both directions are: ${rig.log}")
        rig.feed(data(1, "", END_STREAM))
        assertTrue(rig.log.contains("ended 1 WeFinished"), rig.log.toString())
        assertEquals("late", rig.bodies[1].toString())
    }

    @Test
    fun aRequestPastTheConcurrencyLimitIsRefusedAndTheOthersCarryOn() {
        val rig = ServerRig(settings = H2ServerSettings.Default.withMaxConcurrentStreams(1))
        rig.feed(post(1) + post(3) + data(1, "x", END_STREAM))
        val frames = rig.frames()
        assertEquals(H2Code.RefusedStream.wire, rig.resetCode(frames, 3), "RFC 9113 §5.1.2 REFUSED_STREAM, the client may retry it")
        assertEquals(listOf("request 1 POST /", "contentEnded 1 PeerFinished bytes=1"), rig.log)
    }

    @Test
    fun aFinishedResponseOverAnUnreadRequestIsFollowedByRstStreamNoError() {
        val rig = ServerRig(respond = Respond.With("ok"))
        rig.feed(post(1))
        val frames = rig.frames()
        assertEquals(listOf("1:200"), heads(rig, frames))
        assertEquals(0L, rig.resetCode(frames, 1), "RFC 9113 §8.1: the server asks the client to stop with NO_ERROR")
        assertTrue(rig.log.any { it == "ended 1 WeFinished" }, rig.log.toString())
    }

    private fun heads(
        rig: ServerRig,
        frames: List<Frame>,
    ) = rig.heads(frames).map { (s, f) -> "$s:" + (f.firstOrNull { it.first == ":status" }?.second ?: "-") }

    @Test
    fun framesInFlightOnAStreamTheServerResetAreIgnored() {
        val rig = ServerRig(respond = Respond.With("ok"))
        rig.feed(post(1))
        rig.frames()
        rig.feed(data(1, "late") + frame(WINDOW_UPDATE, 0, 1, int32(10)) + frame(PING, 0, 0, ByteArray(8)))
        val frames = rig.frames()
        assertTrue(frames.none { it.type == GOAWAY || it.type == RST_STREAM }, frames.toString())
        assertTrue(frames.any { it.type == PING && it.flags and ACK != 0 })
    }

    @Test
    fun aHandlerResetEndsTheExchangeWithTheCodeAndTellsTheClient() {
        val rig = ServerRig()
        rig.feed(post(1))
        rig.server.reset(H2Stream(1), H2Code.Cancel)
        val frames = rig.frames()
        assertEquals(H2Code.Cancel.wire, rig.resetCode(frames, 1))
        assertTrue(rig.log.last().startsWith("ended 1 WeReset"), rig.log.toString())
    }

    @Test
    fun anInterimHeadComesBeforeTheFinalOne() {
        val rig = ServerRig()
        rig.feed(get(1))
        assertEquals(H2Answer.Taken, rig.server.interim(H2Stream(1), responseHead(Status.Continue)))
        assertEquals(
            H2Answer.Taken,
            rig.server.respond(H2Stream(1), responseHead(Status.NoContent), MessageContent.None),
        )
        assertEquals(listOf("1:100", "1:204"), heads(rig, rig.frames()))
    }

    // The forced interleaving: the final answer is taken first and the 100 is asked for in the same window, before any flush. The machine
    // refuses the 100 (the stream is answered), so only the final head is written; and an interim taken before the answer is written before it.
    @Test
    fun aHundredAskedForAfterTheFinalAnswerWasTakenIsRefusedAndNeverWritten() {
        val rig = ServerRig()
        rig.feed(post(1))
        assertEquals(H2Answer.Taken, rig.server.respond(H2Stream(1), responseHead(Status.NoContent), MessageContent.None))
        assertEquals(H2Answer.StreamGone, rig.server.interim(H2Stream(1), responseHead(Status.Continue)))
        assertEquals(listOf("1:204"), heads(rig, rig.frames()))
    }

    @Test
    fun aHeadResponseCarriesNoContentWhateverTheHandlerOffers() {
        val rig = ServerRig()
        rig.feed(headers(1, END_STREAM, method("HEAD"), bytes(0x86, 0x84), bytes(0x01, 1) + ascii("h")))
        assertEquals(H2Answer.Taken, rig.server.respond(H2Stream(1), responseHead(Status.Ok, "content-length" to "2"), Once("ok")))
        val frames = rig.frames()
        assertEquals(listOf("1:200"), heads(rig, frames))
        assertTrue(frames.none { it.type == DATA })
        assertTrue(frames.first { it.type == HEADERS }.flags and END_STREAM != 0)
    }

    @Test
    fun respondingTwiceOrToAnUnknownStreamIsStreamGone() {
        val rig = ServerRig()
        rig.feed(get(1))
        assertEquals(H2Answer.Taken, rig.server.respond(H2Stream(1), responseHead(), MessageContent.None))
        assertEquals(H2Answer.StreamGone, rig.server.respond(H2Stream(1), responseHead(), MessageContent.None))
        assertEquals(H2Answer.StreamGone, rig.server.respond(H2Stream(9), responseHead(), MessageContent.None))
        assertEquals(H2Answer.WrongStatus, rig.server.respond(H2Stream(1), responseHead(Status.Continue), MessageContent.None))
    }

    @Test
    fun anExtendedConnectKeepsItsMethodConnectAndItsPathAndSchemeAreInItsKind() {
        var head: RequestHead? = null
        var kind: RequestKind = RequestKind.Plain
        val server =
            H2Server(
                H2ServerSettings.Default.withExtendedConnect(ExtendedConnectUse.On),
                HttpServerOptions.Default,
                BufferFactory.managed(),
            ) { request, _ ->
                head = request.toHead(BufferFactory.managed())
                kind = request.kind
                NoRequestEvents
            }
        val h =
            com.ditchoom.sansio.testkit
                .MachineHarness(
                    server,
                    com.ditchoom.sansio.testkit
                        .VirtualClock(),
                    1 shl 20,
                    1 shl 20,
                )
        h.room(1 shl 20)
        val block =
            method("CONNECT") + bytes(0x86) + literal(":path", "/chat") + literal(":protocol", "websocket") + literal(":authority", "h")
        h.feed(buffer(clientHello + headers(1, END_HEADERS, block)))
        h.flush()
        val seen = head ?: error("the handler never got the request")
        // The method is what the client sent: a handler that routes, logs or authorises on it never mistakes a tunnel for a GET.
        assertEquals(Method.Connect, seen.method)
        assertTrue(seen.method != Method.Get)
        // RFC 8441 section 4: the path travels beside the head, in the kind; an authority with no port takes its scheme's default.
        assertEquals("h:80", seen.target.text)
        assertEquals(RequestKind.ExtendedConnect(ProtocolName("websocket"), Scheme.Http, RequestTarget("/chat")), kind)
    }

    @Test
    fun anExtendedConnectWithAnAuthorityTheTargetFormRefusesIsAStreamErrorNotAConnectionError() {
        val rig = ServerRig(settings = H2ServerSettings.Default.withExtendedConnect(ExtendedConnectUse.On))
        val block = method("CONNECT") + bytes(0x86, 0x84) + literal(":protocol", "websocket") + literal(":authority", "bad host")
        rig.feed(headers(1, END_HEADERS, block))
        assertEquals(H2Code.ProtocolError.wire, rig.resetCode(rig.frames(), 1))
        assertTrue(rig.log.isEmpty(), "the handler never sees it")
    }

    @Test
    fun cookieCrumbsAreJoinedWithASemicolonForTheHandler() {
        val seen = ArrayList<String>()
        var value = ""
        val server =
            H2Server(H2ServerSettings.Default, HttpServerOptions.Default, BufferFactory.managed()) { request, _ ->
                val head = request.toHead(BufferFactory.managed())
                for (i in 0 until head.fields.size) if (head.fields.name(i).text == "cookie") seen.add(latin1(head.fields.value(i)))
                value = seen.joinToString("|")
                NoRequestEvents
            }
        val h =
            com.ditchoom.sansio.testkit
                .MachineHarness(
                    server,
                    com.ditchoom.sansio.testkit
                        .VirtualClock(),
                    1 shl 20,
                    1 shl 20,
                )
        h.room(1 shl 20)
        h.feed(buffer(clientHello + get(1, END_STREAM, literal("cookie", "a=1"), literal("cookie", "b=2"))))
        h.flush()
        assertEquals("a=1; b=2", value, "RFC 9113 §8.2.3")
    }

    @Test
    fun theGoodbyeIsTwoGoAwaysOneRoundTripApart() {
        val rig = ServerRig()
        rig.feed(post(1))
        rig.frames()
        rig.server.close()
        val first = rig.frames()
        assertEquals(2147483647L, rig.goAwayLast(first), "RFC 9113 §6.8: the first GOAWAY names no limit")
        val ping = first.firstOrNull { it.type == PING }
        assertTrue(ping != null, "a PING follows it")
        rig.feed(frame(PING, ACK, 0, ping!!.payload))
        val second = rig.frames()
        assertEquals(1L, rig.goAwayLast(second), "the second one names the last stream taken")
    }

    @Test
    fun aPeerThatFinishesWhileTheGoodbyeWaitsForItsPingIsStillSentTheLastGoAway() {
        // Both sides say goodbye at once: a client with nothing in flight finishes its direction at its own GOAWAY and answers no PING.
        val rig = ServerRig()
        rig.frames()
        rig.server.close()
        assertEquals(2147483647L, rig.goAwayLast(rig.frames()))
        rig.h.finish()
        val second = rig.frames()
        assertEquals(
            0L,
            rig.goAwayLast(second),
            "the last GOAWAY goes out without waiting for an ACK that cannot come (no stream was taken)",
        )
    }

    @Test
    fun aFixedGapSendsTheSecondGoAwayWhenItHasPassed() {
        val rig = ServerRig(settings = H2ServerSettings.Default.withGoodbyeGap(GoodbyeGap.Fixed(1.seconds)))
        rig.feed(post(1))
        rig.frames()
        rig.server.close()
        assertEquals(2147483647L, rig.goAwayLast(rig.frames()))
        rig.h.advance(1_100_000_000L)
        assertEquals(1L, rig.goAwayLast(rig.frames()))
    }

    @Test
    fun aRequestAfterTheSecondGoAwayIsIgnoredNotRefused() {
        val rig = ServerRig()
        rig.server.close()
        val first = rig.frames()
        val ping = first.first { it.type == PING }
        rig.feed(frame(PING, ACK, 0, ping.payload))
        rig.frames()
        rig.feed(get(1))
        assertTrue(rig.log.isEmpty())
    }

    @Test
    fun aClientGoAwayDoesNotStopTheServerAnsweringWhatItHas() {
        val rig = ServerRig()
        rig.feed(post(1) + frame(GOAWAY, 0, 0, int32(0) + int32(0)))
        rig.frames()
        assertEquals(H2Answer.Taken, rig.server.respond(H2Stream(1), responseHead(Status.NoContent), MessageContent.None))
        assertEquals(listOf("1:204"), heads(rig, rig.frames()))
    }

    @Test
    fun enablePushOfOneIsAcceptedAndNeverUsed() {
        val rig = ServerRig(hello = ascii(PREFACE) + settings(0x2 to 1L) + settingsAck)
        val frames = rig.frames()
        assertTrue(frames.none { it.type == GOAWAY || it.type == PUSH_PROMISE })
        rig.feed(get(1))
        rig.server.respond(H2Stream(1), responseHead(Status.NoContent), MessageContent.None)
        assertTrue(rig.frames().none { it.type == PUSH_PROMISE })
    }

    @Test
    fun trailersAreHandedOverWithTheEndOfTheContent() {
        val rig = ServerRig()
        rig.feed(post(1) + data(1, "hi") + headers(1, END_STREAM, literal("x-sum", "7")))
        assertTrue(rig.log.contains("contentEnded 1 PeerFinished bytes=2 trailers=[x-sum=7]"), rig.log.toString())
    }

    @Test
    fun responseTrailersEndTheStream() {
        val rig = ServerRig()
        rig.feed(get(1))
        val trailers = com.ditchoom.http.FieldList(BufferFactory.managed())
        trailers.add(com.ditchoom.sansio.FieldName("x-sum"), "9")
        rig.server.respond(H2Stream(1), responseHead(Status.Ok, "content-length" to "2"), Once("ok", trailers))
        val frames = rig.frames()
        val heads = frames.filter { it.type == HEADERS }
        assertEquals(2, heads.size)
        assertTrue(heads.last().flags and END_STREAM != 0)
        assertTrue(frames.first { it.type == DATA }.flags and END_STREAM == 0)
    }

    @Test
    fun aRequestBodyReadByTheHandlerReturnsItsWindow() {
        val rig = ServerRig()
        rig.feed(post(1) + data(1, "x".repeat(16_000)) + data(1, "x".repeat(16_000)) + data(1, "x".repeat(16_000)))
        val updates = rig.frames().filter { it.type == WINDOW_UPDATE }
        assertTrue(updates.isNotEmpty(), "the connection window is given back as pieces are released")
    }
}
