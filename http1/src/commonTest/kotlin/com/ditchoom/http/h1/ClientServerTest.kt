package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.FieldList
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.RequestEvents
import com.ditchoom.http.Status
import com.ditchoom.http.h1.testkit.LoggedResponse
import com.ditchoom.http.h1.testkit.RecordingMachine
import com.ditchoom.http.h1.testkit.ScriptedContent
import com.ditchoom.http.h1.testkit.requestHead
import com.ditchoom.http.h1.testkit.wire
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.ServerLimits
import com.ditchoom.outcome.End
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.testkit.EventLog
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.view
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The client and server machines of this module talking to each other: two scripted links joined by moving what one
 * writes into the other, each finish included, until neither writes. No network; every exchange is both machines'.
 */
class ClientServerTest {
    /** An echo server: it answers each request, once its content has ended, with that content and a trailer. */
    private inner class Echo(
        val log: EventLog,
    ) : Requests {
        lateinit var server: H1Server

        override fun request(
            request: ReceivedRequest,
            exchange: H1Exchange,
        ): RequestEvents {
            log.event("server got ${request.method} ${request.target}")
            val method = request.method
            val body = StringBuilder()
            return object : RequestEvents {
                override fun piece(content: ByteSegments) {
                    val b = content.view()
                    while (b.hasRemaining()) body.append((b.readByte().toInt() and 0xFF).toChar())
                    content.close()
                }

                override fun contentEnded(
                    end: End,
                    trailers: Fields,
                ) {
                    if (end !is End.PeerFinished) return
                    val trailers = FieldList(BufferFactory.managed()).also { it.add(FieldName("x-length"), body.length.toString()) }
                    val answer =
                        when {
                            method == Method.Head -> MessageContent.None
                            body.isEmpty() -> ScriptedContent(listOf("empty"), trailers)
                            else -> ScriptedContent(body.chunked(3), trailers)
                        }
                    server.respond(exchange, responseHead(Status.Ok, "X-Echo" to "1"), answer)
                }

                override fun ended(end: End) = log.event("server exchange ${exchange.sequence} $end")
            }
        }
    }

    private class Pair(
        options: HttpServerOptions = HttpServerOptions.Default,
    ) {
        val log = EventLog()
        val client = H1Client(H1Settings.Default, testMemory)
        val echo = ClientServerTest().Echo(log)
        val server = H1Server(H1ServerSettings.Default, options, testMemory, echo).also { echo.server = it }
        val c = MachineHarness(LoggedClient(client, log))
        val s = MachineHarness(LoggedServer(server, log))
        var clientFinished = false
        var serverFinished = false

        init {
            c.room(Int.MAX_VALUE)
            s.room(Int.MAX_VALUE)
        }

        /** Moves output both ways, finishes included, until neither side writes. */
        fun run() {
            repeat(1000) {
                c.flush()
                s.flush()
                val toServer = c.writtenHex()
                val toClient = s.writtenHex()
                if (toServer.isEmpty() && toClient.isEmpty()) return
                deliver(toServer, s) { clientFinished = true }
                deliver(toClient, c) { serverFinished = true }
            }
            error("the machines never went quiet")
        }

        private fun deliver(
            hex: String,
            to: MachineHarness,
            finished: () -> Unit,
        ) {
            if (to.isEnded) return
            val text = hexToText(hex)
            val fin = text.endsWith("|Finished|")
            val bytes = text.removeSuffix("|Finished|")
            if (bytes.isNotEmpty() && !to.hasRefused) to.feed(wire(bytes))
            if (fin) {
                finished()
                if (!to.isEnded) to.finish()
            }
        }
    }

    @Test
    fun getsOnOneKeptConnectionThenAnOrderlyCloseFromTheClient() {
        val p = Pair()
        val events = LoggedResponse(p.log)
        assertEquals(Begun.Started, p.client.send(requestHead(Method.Get, "/a", "Host" to "h"), MessageContent.None, events))
        p.run()
        assertEquals(Begun.Started, p.client.send(requestHead(Method.Get, "/b", "Host" to "h"), MessageContent.None, events))
        p.run()
        p.client.close()
        p.run()
        val t = p.log.transcript()
        assertEquals(2, events.ends, t)
        assertTrue(t.contains("message(656d707479)"), t)
        assertTrue(events.endList.all { it is End.PeerFinished }, t)
        assertTrue(p.c.isEnded && p.s.isEnded, t)
        assertEquals(2, Regex("end\\(Failure/End/ByPeer/PeerFinished").findAll(t).count(), "both links end in order\n$t")
    }

    @Test
    fun aChunkedPostIsEchoedChunkedWithItsTrailer() {
        val p = Pair()
        val events = LoggedResponse(p.log)
        val trailers = FieldList(BufferFactory.managed()).also { it.add(FieldName("x-sum"), "9") }
        p.client.send(requestHead(Method.Post, "/up", "Host" to "h"), ScriptedContent(listOf("Wiki", "pedia"), trailers), events)
        p.run()
        val t = p.log.transcript()
        assertTrue(
            t.contains(
                "message(57696b697065646961);exchange PeerFinished Failure/End/ByPeer/PeerFinished trailers=[x-length=9]",
            ),
            t,
        )
    }

    @Test
    fun aLengthFramedPutWaitsFor100ContinueAndHeadHasNoContent() {
        val p = Pair()
        val events = LoggedResponse(p.log)
        p.client.send(
            requestHead(Method.Put, "/x", "Host" to "h", "Content-Length" to "5", "Expect" to "100-continue"),
            ScriptedContent(listOf("hello")),
            events,
        )
        p.run()
        assertTrue(p.log.transcript().contains("head 100 "), p.log.transcript())
        assertTrue(p.log.transcript().contains("message(68656c6c6f)"), p.log.transcript())
        p.client.send(requestHead(Method.Head, "/x", "Host" to "h"), MessageContent.None, events)
        p.run()
        assertEquals(2, events.ends)
        assertTrue(events.endList.all { it is End.PeerFinished }, p.log.transcript())
    }

    @Test
    fun anUpgradeSwitchesBothSidesToTheirMachinesAbove() {
        val log = EventLog()
        val client = H1Client(H1Settings.Default, testMemory)
        val serverAbove = RecordingMachine(log)
        val clientAbove = RecordingMachine(log)
        lateinit var server: H1Server
        server =
            H1Server(H1ServerSettings.Default, HttpServerOptions.Default, testMemory) { _, x ->
                server.switchTo(
                    x,
                    responseHead(Status.SwitchingProtocols, "Upgrade" to "websocket", "Connection" to "upgrade"),
                    serverAbove,
                )
                object : RequestEvents {
                    override fun piece(content: ByteSegments) = content.close()

                    override fun contentEnded(
                        end: End,
                        trailers: Fields,
                    ) = Unit

                    override fun ended(end: End) = log.event("server exchange $end")
                }
            }
        val c = MachineHarness(client)
        val s = MachineHarness(server)
        c.room(Int.MAX_VALUE)
        s.room(Int.MAX_VALUE)
        client.upgrade(
            requestHead(Method.Get, "/ws", "Host" to "h", "Upgrade" to "websocket", "Connection" to "upgrade"),
            MessageContent.None,
            LoggedResponse(log),
            clientAbove,
        )
        c.flush()
        s.feed(c.writtenBytes())
        s.flush()
        c.feed(s.writtenBytes())
        c.flush()
        s.feed(wire("from client"))
        c.feed(wire("from server"))
        val t = log.transcript()
        assertTrue(t.contains("server exchange Failure/End/ByUs/WeFinished"), t)
        assertTrue(t.contains("exchange PeerFinished Failure/End/ByPeer/PeerFinished"), t)
        assertEquals(2, Regex("above opened").findAll(t).count(), t)
        assertTrue(t.contains("partial(66726f6d20636c69656e74"), t)
        assertTrue(t.contains("66726f6d20736572766572"), t)
    }

    @Test
    fun aRequestTheServerRefusesEndsBothSidesTyped() {
        // The client writes what it is given; the server refuses a request line past its head bound with 414.
        val p =
            Pair(
                HttpServerOptions.Default.withLimits(
                    ServerLimits.Default.withHead(HeadLimits.Default.withMaxHeadBytes(64.bytes)),
                ),
            )
        val events = LoggedResponse(p.log)
        p.client.send(requestHead(Method.Get, "/" + "a".repeat(100), "Host" to "h"), MessageContent.None, events)
        p.run()
        val t = p.log.transcript()
        assertTrue(t.contains("head 414 "), t)
        assertEquals(1, events.ends, t)
        assertTrue(t.contains("end(Failure/End/Broke/Overrun(which=HttpLimit.RequestLineBytes"), t)
    }
}
