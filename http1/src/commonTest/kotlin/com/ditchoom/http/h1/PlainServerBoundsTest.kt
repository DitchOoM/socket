package com.ditchoom.http.h1

import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.MessageContent
import com.ditchoom.http.RequestEvents
import com.ditchoom.http.Status
import com.ditchoom.http.h1.testkit.wire
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.ServerWaits
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Limit
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.testkit.EventLog
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The server machine as the published API gives it, with no handler form ([H1Handlers]): what a client sends behind a request that may switch,
 * what arrives after the answer, and a head larger than the output's room are bounded as they are for handlers.
 */
class PlainServerBoundsTest {
    private val second = 1_000_000_000L
    private val upgrade = "GET /chat HTTP/1.1\r\nHost: h\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\n"
    private val post = "POST / HTTP/1.1\r\nHost: h\r\n"

    @Test
    fun whatIsSentBehindAnUnansweredUpgradeIsHeldToItsBound() {
        val rig = ServerRig(hold = 4 * H1Serving.AHEAD_BYTES)
        rig.h.feed(upgrade)
        val piece = "a".repeat(4096)
        var sent = 0
        while (!rig.h.isEnded && sent < 3 * H1Serving.AHEAD_BYTES) {
            rig.h.feed(piece)
            sent += piece.length
        }
        assertTrue(rig.h.isEnded, "$sent bytes were held, without a bound")
        assertTrue(sent <= H1Serving.AHEAD_BYTES + piece.length, "$sent")
        assertTrue(
            rig.log.transcript().contains("${End.Overrun(Limit.MessageBytes, H1Serving.AHEAD_BYTES.toLong())}"),
            rig.log.transcript(),
        )
    }

    @Test
    fun contentWithoutAnEndAfterTheAnswerIsReadToTheBound() {
        val rig = ServerRig(answer = answerWith("ok"))
        rig.h.feed(post + "Transfer-Encoding: chunked\r\n\r\n")
        val chunk = "1000\r\n" + "a".repeat(4096) + "\r\n"
        var sent = 0L
        while (!rig.h.writtenHex().contains("|Finished|")) {
            rig.h.feed(chunk)
            sent += chunk.length
            check(sent < 4 * H1Serving.LEFT_BYTES) { "read on for ever" }
        }
        assertTrue(sent >= H1Serving.LEFT_BYTES - chunk.length, "$sent")
    }

    @Test
    fun contentThatIsAnsweredLaterIsBoundedFromTheAnswer() {
        val rig = ServerRig()
        rig.h.feed(post + "Transfer-Encoding: chunked\r\n\r\n")
        val chunk = "1000\r\n" + "a".repeat(4096) + "\r\n"
        repeat(100) { rig.h.feed(chunk) } // 400 KiB before the answer: the handler may read on
        assertFalse(rig.h.isEnded)
        rig.server.respond(rig.requests.exchanges[0], responseHead(Status.Ok, "Content-Length" to "0"), MessageContent.None)
        rig.h.flush()
        var sent = 0L
        var finished = rig.h.writtenHex().contains("|Finished|")
        while (!finished) {
            rig.h.feed(chunk)
            sent += chunk.length
            check(sent < 4 * H1Serving.LEFT_BYTES) { "read on for ever" }
            finished = rig.h.writtenHex().contains("|Finished|")
        }
        assertTrue(sent >= H1Serving.LEFT_BYTES - chunk.length, "$sent")
    }

    @Test
    fun contentThatTricklesAfterTheAnswerIsReadForItsTime() {
        val rig = ServerRig(answer = answerWith("ok"))
        rig.h.feed(post + "Content-Length: 100\r\n\r\n")
        repeat(29) {
            rig.h.advance(second)
            rig.h.feed("a")
            assertFalse(rig.h.writtenHex().contains("|Finished|"), "after $it s")
        }
        rig.h.advance(2 * second)
        assertTrue(rig.h.writtenHex().contains("|Finished|"))
    }

    @Test
    fun aHeadLargerThanTheOutputsRoomGoesOut() {
        val large = "v".repeat(20_000)
        val rig = RoomOutlet()
        val requests =
            LoggedRequests(EventLog()) { server, _, exchange ->
                server.respond(exchange, responseHead(Status.Ok, "x-large" to large, "Content-Length" to "0"), MessageContent.None)
            }
        val server = H1Server(H1ServerSettings.Default, HttpServerOptions.Default, testMemory, requests).also { requests.server = it }
        server.onFlush(rig, Nanos(0))
        val request = wire("GET / HTTP/1.1\r\nHost: h\r\n\r\n")
        server.onBytes(inletOf(request), Mark.None, Nanos(0))
        assertEquals(
            Next.wakeAt(
                Nanos(
                    ServerWaits.Default.idle
                        .toDuration()
                        .inWholeNanoseconds,
                ),
            ),
            server.onFlush(rig, Nanos(0)),
            "idle again, nothing owed",
        )
        assertEquals("HTTP/1.1 200 OK\r\nx-large: $large\r\ncontent-length: 0\r\n\r\n", rig.written())
    }

    /** Answers each request at once with content that is what its request content brings, as an echo or a proxy does. */
    private class Echo : Requests {
        lateinit var server: H1Server

        override fun request(
            request: ReceivedRequest,
            exchange: H1Exchange,
        ): RequestEvents {
            val mine = Mine()
            server.respond(exchange, responseHead(Status.Ok), mine)
            return mine
        }

        private class Mine :
            RequestEvents,
            MessageContent {
            private val queue = ArrayDeque<ByteSegments>()
            private var done = false
            private var finished = false

            override fun piece(content: ByteSegments) {
                queue.addLast(content)
            }

            override fun contentEnded(
                end: End,
                trailers: Fields,
            ) {
                done = true
            }

            override fun ended(end: End) = Unit

            override fun writeTo(out: ContentOutlet) {
                while (queue.isNotEmpty()) {
                    if (out.piece(queue.first()) != Put.Taken) return
                    queue.removeFirst()
                }
                if (done && !finished && out.finish(Fields.Empty) == Put.Taken) finished = true
            }
        }
    }

    private fun echoRig(): Pair<MachineHarness, Echo> {
        val echo = Echo()
        val server = H1Server(H1ServerSettings.Default, HttpServerOptions.Default, testMemory, echo).also { echo.server = it }
        val h = MachineHarness(server, VirtualClock(), 256 * 1024, 256 * 1024)
        h.room(Int.MAX_VALUE)
        return h to echo
    }

    @Test
    fun anAppThatAnswersWhileItReadsIsNotCutBeforeItsResponseEnds() {
        val (h, _) = echoRig()
        h.feed(post + "Transfer-Encoding: chunked\r\n\r\n")
        val chunk = "1000\r\n" + "a".repeat(4096) + "\r\n"
        var wrote = 0
        repeat(256) {
            h.feed(chunk)
            wrote += h.written().length
        }
        assertFalse(h.isEnded)
        h.feed("0\r\n\r\n")
        val tail = h.written()
        assertTrue(tail.endsWith("0\r\n\r\n"), tail)
        assertTrue(wrote >= 1024 * 1024, "$wrote")
        h.feed("GET / HTTP/1.1\r\nHost: h\r\n\r\n")
        val next = h.written()
        assertTrue(next.startsWith("HTTP/1.1 200 OK"), next)
        assertFalse(h.isEnded)
    }

    @Test
    fun anExchangeThatTakesMinutesIsNotCutWhileBytesKeepComing() {
        val (h, _) = echoRig()
        h.feed(post + "Content-Length: 30\r\n\r\n")
        repeat(30) {
            h.advance(10 * second)
            h.feed("a")
        }
        assertFalse(h.isEnded)
        val sent = h.written()
        assertTrue(sent.contains("HTTP/1.1 200 OK"), sent)
        assertTrue(sent.endsWith("0\r\n\r\n"), sent)
        assertFalse(sent.contains("connection: close"), sent)
        assertEquals(30, "1\r\na\r\n".toRegex().findAll(sent).count(), "every byte came back")
    }

    private fun inletOf(bytes: com.ditchoom.buffer.ReadBuffer) =
        object : Inlet {
            override val bytes = bytes

            override fun keep(length: Int): ByteSegments = error("no content is read")

            override fun keep(
                length: Int,
                credit: com.ditchoom.sansio.Credit,
            ): ByteSegments = error("no content is read")
        }
}
