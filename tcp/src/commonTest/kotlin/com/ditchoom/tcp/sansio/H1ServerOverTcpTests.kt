@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, ExperimentalHttpApi::class, com.ditchoom.http.InternalHttpApi::class)

package com.ditchoom.tcp.sansio

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.MessageContent
import com.ditchoom.http.RequestEvents
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.h1.H1Server
import com.ditchoom.http.h1.H1ServerSettings
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.SessionClosed
import com.ditchoom.sansio.testkit.ConstantBody
import com.ditchoom.sansio.testkit.view
import com.ditchoom.tcp.AcceptedOnce
import com.ditchoom.tcp.FAKE_SERVER
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.asTestConnection
import com.ditchoom.tcp.bindLoopback
import com.ditchoom.tcp.client
import com.ditchoom.tcp.server
import com.ditchoom.tcp.transport
import com.ditchoom.tcp.writeOrThrow
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readCopyOrNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

/**
 * The HTTP/1.1 server machine on real loopback TCP: each accepted connection runs an [H1Server] session through
 * [transport], the same pump a dialled connection uses, and a plain socket client speaks HTTP/1.1 to it. Every
 * platform with sockets (Node, not the browser).
 */
class H1ServerOverTcpTests {
    /** Answers every request, once its content ended, with that content (or "empty") in one length-framed piece. */
    private class Echo : MachineFactory {
        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine {
            lateinit var server: H1Server
            server =
                H1Server(H1ServerSettings.Default, HttpServerOptions.Default, BufferFactory.managed()) { _, exchange ->
                    val body = StringBuilder()
                    object : RequestEvents {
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
                            val text = body.ifEmpty { "empty" }.toString()
                            val fields = FieldList(BufferFactory.managed())
                            fields.add(FieldName("content-length"), text.length.toString())
                            server.respond(exchange, ResponseHead(Status.Ok, HttpVersion.Http11, fields), Once(ascii(text)))
                        }

                        override fun ended(end: End) = Unit
                    }
                }
            return server
        }

        override fun verdict(end: Failure): Failure = end
    }

    private class Once(
        private val piece: ReadBuffer,
    ) : MessageContent {
        private var step = 0

        override fun writeTo(out: ContentOutlet) {
            if (step == 0 && out.offer(ConstantBody(piece))) step = 1
            if (step == 1 && out.finish(Fields.Empty) == Put.Taken) step = 2
        }
    }

    @Test
    fun pipelinedRequestsOnOneConnectionAreAnsweredInOrderAndTheConnectionEndsInOrder() =
        runTest {
            val net = FakeNetwork(this)
            val sessions = CompletableDeferred<SessionClosed>()
            val server = net.server()
            val accepted = net.bindLoopback(server)
            val serving =
                launch {
                    accepted.collect { socket ->
                        launch {
                            val session = Session(Echo(), Limits.Default, Reconnect.Never)
                            sessions.complete(session.runOn(socket.asTestConnection().transport(TransportConfig.Default.leaked())))
                        }
                    }
                }
            val client = net.client()
            client.open(Dial(FAKE_SERVER, server.port()))
            client.writeOrThrow(
                ascii(
                    "GET /a HTTP/1.1\r\nHost: h\r\n\r\n" +
                        "POST /b HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n4\r\nWiki\r\n5\r\npedia\r\n0\r\n\r\n" +
                        "PUT /c HTTP/1.1\r\nHost: h\r\nContent-Length: 3\r\nConnection: close\r\n\r\nabc",
                ),
            )
            val expected =
                "HTTP/1.1 200 OK\r\ncontent-length: 5\r\n\r\nempty" +
                    "HTTP/1.1 200 OK\r\ncontent-length: 9\r\n\r\nWikipedia" +
                    "HTTP/1.1 200 OK\r\ncontent-length: 3\r\nconnection: close\r\n\r\nabc"
            val got = withTimeoutOrNull(8.seconds) { readAtLeast(client.asTestConnection(), expected.length) } ?: error("responses: $seen")
            assertEquals(expected, got)
            // As an HTTP client does on `connection: close`: the response read, it closes. The server had finished.
            client.close()
            val closed = withTimeoutOrNull(8.seconds) { sessions.await() } ?: error("session never ended: $seen")
            assertIs<End.PeerFinished>(closed.last, "both directions finished, ours first")
            server.close()
            serving.cancel()
        }

    @Test
    fun anAcceptedConnectionRunsOnceAndASecondRunEndsTyped() =
        runTest {
            val net = FakeNetwork(this)
            val second = CompletableDeferred<Failure>()
            val server = net.server()
            val accepted = net.bindLoopback(server)
            val serving =
                launch {
                    accepted.collect { socket ->
                        launch {
                            val transport = socket.asTestConnection().transport(TransportConfig.Default.leaked())
                            val session = Session(Echo(), Limits.Default, Reconnect.Never)
                            session.runOn(transport)
                            second.complete(transport.run(Session(Echo(), Limits.Default, Reconnect.Never).driven))
                        }
                    }
                }
            val client = net.client()
            client.open(Dial(FAKE_SERVER, server.port()))
            client.writeOrThrow(ascii("GET / HTTP/1.1\r\nHost: h\r\nConnection: close\r\n\r\n"))
            withTimeout(20.seconds) { readAtLeast(client.asTestConnection(), ONE_EMPTY_CLOSE.length) }
            client.close()
            val end = withTimeout(10.seconds) { second.await() }
            assertSame<Failure>(AcceptedOnce, end)
            server.close()
            serving.cancel()
        }

    @Test
    fun aServerThatEndsTheConnectionIsSeenToEndItWithoutTheClientClosingFirst() =
        runTest {
            val net = FakeNetwork(this)
            // The server finishes after the response `connection: close` asked for; the client reads to that end.
            val server = net.server()
            val accepted = net.bindLoopback(server)
            val serving =
                launch {
                    accepted.collect { socket ->
                        launch {
                            Session(
                                Echo(),
                                Limits.Default,
                                Reconnect.Never,
                            ).runOn(socket.asTestConnection().transport(TransportConfig.Default.leaked()))
                        }
                    }
                }
            val client = net.client()
            client.open(Dial(FAKE_SERVER, server.port()))
            client.writeOrThrow(ascii("GET / HTTP/1.1\r\nHost: h\r\nConnection: close\r\n\r\n"))
            assertEquals(ONE_EMPTY_CLOSE, withTimeout(10.seconds) { readToEnd(client.asTestConnection()) })
            client.close()
            server.close()
            serving.cancel()
        }

    @Test
    fun aCloseDelimitedResponseEndsWhereTheServerEndsTheConnection() =
        runTest {
            val net = FakeNetwork(this)
            // An HTTP/1.0 request answered with no length: the content ends only where the connection does, so the
            // client knows it is whole only when it reads the server's end, before it closes anything itself.
            val sessions = CompletableDeferred<SessionClosed>()
            val server = net.server()
            val accepted = net.bindLoopback(server)
            val serving =
                launch {
                    accepted.collect { socket ->
                        launch {
                            val session = Session(UntilClose(), Limits.Default, Reconnect.Never)
                            sessions.complete(session.runOn(socket.asTestConnection().transport(TransportConfig.Default.leaked())))
                        }
                    }
                }
            val client = net.client()
            client.open(Dial(FAKE_SERVER, server.port()))
            client.writeOrThrow(ascii("GET / HTTP/1.0\r\nHost: h\r\n\r\n"))
            assertEquals(
                "HTTP/1.1 200 OK\r\nconnection: close\r\n\r\n$UNTIL_CLOSE_CONTENT",
                withTimeout(10.seconds) { readToEnd(client.asTestConnection()) },
            )
            client.close()
            val closed = withTimeoutOrNull(8.seconds) { sessions.await() } ?: error("session never ended")
            assertIs<End.PeerFinished>(closed.last, "both directions finished, ours first")
            server.close()
            serving.cancel()
        }

    /** Answers every request with [UNTIL_CLOSE_CONTENT] and no length field: close-delimited for an HTTP/1.0 client. */
    private class UntilClose : MachineFactory {
        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine {
            lateinit var server: H1Server
            server =
                H1Server(H1ServerSettings.Default, HttpServerOptions.Default, BufferFactory.managed()) { _, exchange ->
                    object : RequestEvents {
                        override fun piece(content: ByteSegments) = content.close()

                        override fun contentEnded(
                            end: End,
                            trailers: Fields,
                        ) {
                            if (end !is End.PeerFinished) return
                            val head = ResponseHead(Status.Ok, HttpVersion.Http11, FieldList(BufferFactory.managed()))
                            server.respond(exchange, head, Once(ascii(UNTIL_CLOSE_CONTENT)))
                        }

                        override fun ended(end: End) = Unit
                    }
                }
            return server
        }

        override fun verdict(end: Failure): Failure = end
    }

    private val seen = StringBuilder()

    /** Reads until [count] characters arrived, or the server ended. */
    private suspend fun readAtLeast(
        client: TcpConnection,
        count: Int,
    ): String {
        val text = StringBuilder()
        while (text.length < count) {
            val b = client.readCopyOrNull() ?: break
            while (b.hasRemaining()) text.append((b.readByte().toInt() and 0xFF).toChar())
            b.freeIfNeeded()
            seen.clear()
            seen.append(text)
        }
        return text.toString()
    }

    private suspend fun readToEnd(client: TcpConnection): String {
        val text = StringBuilder()
        while (true) {
            val b = client.readCopyOrNull() ?: return text.toString()
            while (b.hasRemaining()) text.append((b.readByte().toInt() and 0xFF).toChar())
            b.freeIfNeeded()
        }
    }

    private companion object {
        const val UNTIL_CLOSE_CONTENT = "content to the end"
        const val ONE_EMPTY_CLOSE = "HTTP/1.1 200 OK\r\ncontent-length: 5\r\nconnection: close\r\n\r\nempty"
    }
}

/** [text]'s characters as bytes, one each. */
private fun ascii(text: String): ReadBuffer {
    val b = BufferFactory.managed().allocate(text.length.bytes)
    for (c in text) b.writeByte(c.code.toByte())
    b.resetForRead()
    return b
}

// A constant body offered as owned segments; a full outlet hands them back, and they are closed.
private fun ContentOutlet.offer(body: ConstantBody): Boolean {
    val segments = body.segments()
    if (piece(segments) == Put.Taken) return true
    segments.close()
    return false
}
