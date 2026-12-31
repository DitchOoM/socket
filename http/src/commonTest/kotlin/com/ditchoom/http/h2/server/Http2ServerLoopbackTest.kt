@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.h2.server

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.NotProcessed
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.Trailers
import com.ditchoom.http.client.raw
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.h2.client.Http2Connection
import com.ditchoom.http.h2.client.connectHttp2
import com.ditchoom.http.server.HttpListener
import com.ditchoom.http.server.servedBy
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The HTTP/2 server of `:http` on every socket platform: a real loopback TCP listener, answered by this library's own client. One test
 * per rule of the server's io: a full-duplex echo, a handler that throws, and a graceful stop.
 */
class Http2ServerLoopbackTest {
    private val ok = ResponseHead(Status.Ok, HttpVersion.Http2, Fields.Empty)

    private fun request(
        method: Method,
        path: String,
    ): RequestHead = RequestHead(method, RequestTarget(path), HttpVersion.Http2, FieldList(BufferFactory.managed()))

    private suspend fun Http2ServerExchange.answer(text: String): Responded = respond(ok) { write { writeText(text) }.let { } }

    private fun <T> Outcome<T, Failure>.value(): T = fold({ it }, { fail("failed: $it") })

    private fun <T> Outcome<T, Failure>.failure(): Failure = fold({ fail("succeeded with $it") }, { it })

    private class Rig(
        val owner: ConnectionScope,
        val server: HttpListener<Http2ServerExchange>,
        val client: Http2Connection,
    )

    private suspend fun rig(onRequest: suspend Http2ServerExchange.() -> Responded): Rig {
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default)
        val server =
            owner
                .bindHttp2(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), ServerTls.Plaintext)
                .servedBy(onRequest)
                .value()
        val transport = TcpConnection.transport(Dial("127.0.0.1", server.port), ClientTls.Plaintext, config = TransportConfig.Default)
        val client = owner.connectHttp2(transport, Origin.Http("127.0.0.1", server.port)).value()
        return Rig(owner, server, client)
    }

    private suspend fun Http2Connection.text(
        method: Method,
        path: String,
    ): String {
        val response = send(request(method, path)).value().response().value()
        val text = StringBuilder()
        response.body.readEach { text.append(readString()) }
        response.close()
        return text.toString()
    }

    @Test
    fun anEchoAnswersEachChunkBeforeTheRequestEndsSoItIsFullDuplex() =
        runTest {
            withContext(Dispatchers.Default) {
                withTimeout(30.seconds) {
                    val rig =
                        rig {
                            respond(ok) { request.body.readEach { this@respond.write(this).let { } } }
                        }
                    val echoed =
                        rig.client
                            .exchange(request(Method.Post, "/echo")) {
                                body.write { writeText("one") }.value()
                                val response = response().value()
                                val seen = StringBuilder()
                                // The server answers "one" while our request is still open: nothing was closed yet.
                                while (seen.length < 3) response.body.read { seen.append(readString()) }.value()
                                assertEquals("one", seen.toString())
                                body.write { writeText("two") }.value()
                                body.closeWrite().value()
                                response.body.readEach { seen.append(readString()) }
                                response.close()
                                seen.toString()
                            }.value()
                    assertEquals("onetwo", echoed)
                    // Both sides say goodbye at once (the owner ends the client and the server together).
                    rig.owner.shutdown()
                }
            }
        }

    @Test
    fun aHandlerThatThrowsResetsOnlyItsOwnStream() =
        runTest {
            withContext(Dispatchers.Default) {
                withTimeout(30.seconds) {
                    val rig =
                        rig {
                            if (request.head.target.toString() == "/boom") error("handler failed")
                            answer("fine")
                        }
                    val boom =
                        rig.client
                            .send(request(Method.Get, "/boom"))
                            .value()
                            .response()
                            .failure()
                    val reset = assertIs<End.PeerReset>(boom.raw())
                    assertEquals(H2Code.InternalError, reset.code)
                    // The connection and its other streams go on.
                    assertEquals("fine", rig.client.text(Method.Get, "/ok"))
                    assertEquals("fine", rig.client.text(Method.Get, "/ok-again"))
                    rig.owner.shutdown()
                }
            }
        }

    @Test
    fun aGracefulStopLetsTheRequestsInFlightFinishAndOurClientRetriesTheOnesAboveTheLastId() =
        runTest {
            withContext(Dispatchers.Default) {
                withTimeout(30.seconds) {
                    val started = CompletableDeferred<Unit>()
                    val gate = CompletableDeferred<Unit>()
                    val rig =
                        rig {
                            if (request.head.target.toString() == "/slow") {
                                started.complete(Unit)
                                gate.await()
                                answer("slow-done")
                            } else {
                                answer("quick")
                            }
                        }
                    val slow = async { rig.client.text(Method.Get, "/slow") }
                    started.await()
                    rig.server.stopAccepting()
                    // After the goodbye, a new request is not acted on: our client reports it NotProcessed, safe to send elsewhere.
                    var refused: Failure? = null
                    while (refused == null) {
                        val sent = rig.client.send(request(Method.Get, "/quick"))
                        sent.fold(
                            { call ->
                                call.response().fold({ response ->
                                    response.close()
                                }, { refused = it })
                            },
                            { refused = it },
                        )
                        if (refused == null) delay(10.milliseconds)
                    }
                    assertIs<NotProcessed>(refused)
                    gate.complete(Unit)
                    assertEquals("slow-done", slow.await())
                    rig.owner.shutdown()
                }
            }
        }

    @Test
    fun trailersAndAnInterimHeadReachTheClient() =
        runTest {
            withContext(Dispatchers.Default) {
                withTimeout(30.seconds) {
                    val rig =
                        rig {
                            interim(ResponseHead(Status(103), HttpVersion.Http2, Fields.Empty)).value()
                            respond(ok) {
                                write { writeText("body") }.value()
                                val trailers = FieldList(BufferFactory.managed())
                                trailers.add(FieldName("x-done"), "yes")
                                closeWrite(trailers).value()
                            }
                        }
                    val response =
                        rig.client
                            .send(request(Method.Get, "/t"))
                            .value()
                            .response()
                            .value()
                    val text = StringBuilder()
                    response.body.readEach { text.append(readString()) }
                    assertEquals("body", text.toString())
                    val trailers = assertIs<Trailers.Received>(response.trailers())
                    assertEquals(1, trailers.fields.size)
                    assertTrue(trailers.fields.name(0).text == "x-done")
                    response.close()
                    rig.owner.shutdown()
                }
            }
        }

    @Test
    fun anUnknownExpectationIsAnswered417ByTheRealServer() =
        runTest {
            withContext(Dispatchers.Default) {
                withTimeout(30.seconds) {
                    var ran = false
                    val rig =
                        rig {
                            ran = true
                            answer("never")
                        }
                    val fields = FieldList(BufferFactory.managed())
                    fields.add(FieldName("expect"), "bogus")
                    val head = RequestHead(Method.Get, RequestTarget("/x"), HttpVersion.Http2, fields)
                    val response =
                        rig.client
                            .send(head)
                            .value()
                            .response()
                            .value()
                    assertEquals(417, response.head.status.code)
                    assertTrue(!ran, "the handler never ran")
                    response.close()
                    rig.owner.shutdown()
                }
            }
        }
}
