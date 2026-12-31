package com.ditchoom.http

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.client.get
import com.ditchoom.http.client.httpClient
import com.ditchoom.http.h2.client.Http2Connection
import com.ditchoom.http.h2.client.connectHttp2
import com.ditchoom.http.h2.server.Http2Security
import com.ditchoom.http.h2.server.Http2ServerExchange
import com.ditchoom.http.h2.server.bindHttp2
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.leakkit.Reader
import com.ditchoom.leakkit.everyRunComesBack
import com.ditchoom.leakkit.everyRunTest
import com.ditchoom.leakkit.mayThrow
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Fields
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.bindTcp
import com.ditchoom.tcp.connectTcp
import com.ditchoom.tcp.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.fail

/**
 * Every run of the process's pool is back once the owner ended, whatever became of the bodies: kept and closed, read in part, not read,
 * thrown out of, and whichever side ended the connection. On the pool the connections use by default and not on a counting factory: a view
 * cut from pooled memory may take a share of its run, which only the pool itself shows.
 */
class EveryRunComesBackTest {
    private val text = "0123456789".repeat(40)

    private fun <T> Outcome<T, Failure>.value(): T = fold({ it }, { fail("failed: $it") })

    private val loopback = BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral)

    private val ok = ResponseHead(Status.Ok, HttpVersion.Http2, Fields.Empty)

    private fun post() = RequestHead(Method.Post, RequestTarget("/x"), HttpVersion.Http2, FieldList(BufferFactory.managed()))

    private suspend fun ConnectionScope.http2(onRequest: suspend Http2ServerExchange.() -> Responded): Http2Connection {
        val server = bindHttp2(Http2Security.Cleartext, loopback, onRequest = onRequest).value()
        val link = TcpConnection.transport(Dial("127.0.0.1", server.port), ClientTls.Plaintext, config = TransportConfig.Default)
        return connectHttp2(link, Origin.Http("127.0.0.1", server.port)).value()
    }

    /** Three requests with a body on each of three connections: [server] reads the request's, [client] the response's. */
    private suspend fun ConnectionScope.http2Bodies(
        server: Reader,
        client: Reader,
    ) = repeat(CONNECTIONS) {
        val connection =
            http2 {
                server.read(request.body)
                respond(ok) { write { writeText(text) }.let { } }
            }
        repeat(3) {
            mayThrow {
                connection
                    .exchange(post()) {
                        body.write { writeText(text) }.let { }
                        body.closeWrite().let { }
                        response().fold({ answer ->
                            client.read(answer.body)
                            answer.close()
                        }, { })
                    }.let { }
            }
        }
    }

    @Test
    fun http2ServerHoweverItReadsTheRequest() =
        everyRunTest {
            for (r in Reader.entries) everyRunComesBack("h2 server $r") { it.http2Bodies(r, Reader.LeavesIt) }
        }

    @Test
    fun http2ClientHoweverItReadsTheResponse() =
        everyRunTest {
            for (r in Reader.entries) everyRunComesBack("h2 client $r") { it.http2Bodies(Reader.LeavesIt, r) }
        }

    /** A plain HTTP/1.1 server of a line or two: it answers each request with [text]. */
    private suspend fun ConnectionScope.http1Server(): Port {
        val listener = bindTcp(loopback, ServerTls.Plaintext).value()
        CoroutineScope(Dispatchers.Default).launch {
            listener.serve {
                var seen = ""
                readEach {
                    seen += readString()
                    while ("\r\n\r\n" in seen) {
                        seen = seen.substringAfter("\r\n\r\n")
                        this@serve.write { writeText("HTTP/1.1 200 OK\r\ncontent-length: ${text.length}\r\n\r\n$text") }.let { }
                    }
                }.let { }
            }
        }
        return listener.port
    }

    @Test
    fun http1ClientHoweverItReadsTheResponse() =
        everyRunTest {
            for (r in Reader.entries) {
                everyRunComesBack("h1 client $r") { owner ->
                    val port = owner.http1Server()
                    repeat(CONNECTIONS) {
                        mayThrow {
                            owner.httpClient().get("http://127.0.0.1:${port.number}/x") { r.read(body) }.let { }
                        }
                    }
                }
            }
        }

    @Test
    fun aTcpConnectionHoweverItIsRead() =
        everyRunTest {
            for (r in Reader.entries) {
                everyRunComesBack("tcp $r") { owner ->
                    val listener = owner.bindTcp(loopback, ServerTls.Plaintext).value()
                    CoroutineScope(Dispatchers.Default).launch {
                        listener.serve {
                            write { writeText(text) }.let { }
                            closeWrite().let { }
                            readEach { skip() }.let { }
                        }
                    }
                    repeat(CONNECTIONS) {
                        mayThrow {
                            owner.connectTcp(Dial("127.0.0.1", listener.port), ClientTls.Plaintext) { r.read(this) }.let { }
                        }
                    }
                }
            }
        }

    /** An HTTP/2 server's connections that end at each point of the opening. */
    @Test
    fun http2ServerConnectionsThatEndEarly() =
        everyRunTest {
            val preface = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"
            for (said in listOf("", preface.take(10), preface, preface + "\u0000\u0000", "GET / HTTP/1.1\r\n\r\n")) {
                everyRunComesBack("h2 server heard '${said.length}' octets") { owner ->
                    val server = owner.bindHttp2(Http2Security.Cleartext, loopback) { respond(ok) }.value()
                    repeat(CONNECTIONS) {
                        owner
                            .connectTcp(
                                Dial("127.0.0.1", server.port),
                                ClientTls.Plaintext,
                            ) { if (said.isNotEmpty()) write { writeText(said) }.let { } }
                            .let { }
                    }
                }
            }
        }

    private companion object {
        const val CONNECTIONS = 3
    }
}
