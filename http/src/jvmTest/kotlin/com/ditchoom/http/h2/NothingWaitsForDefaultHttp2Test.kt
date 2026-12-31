@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.h2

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
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.h2.client.connectHttp2
import com.ditchoom.http.h2.server.Http2Security
import com.ditchoom.http.h2.server.Http2ServerOptions
import com.ditchoom.http.h2.server.bindHttp2
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Fields
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.transport
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.HeldDefault
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * An HTTP/2 server accepts, answers and stops while `Dispatchers.Default` runs nothing ([HeldDefault]). Only the app's handlers run there
 * unless the app says otherwise, so this one says otherwise.
 */
class NothingWaitsForDefaultHttp2Test {
    private fun <T> Outcome<T, Failure>.value(): T = fold({ it }, { fail("failed: $it") })

    @Test
    fun aServerAcceptsAnswersAndStops() =
        HeldDefault.during {
            recordedBlocking {
                withTimeout(20.seconds) {
                    connectionScope {
                        val server =
                            bindHttp2(
                                Http2Security.Cleartext,
                                BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                                Http2ServerOptions.Default.withWorkers(Dispatchers.IO),
                            ) {
                                respond(ResponseHead(Status.Ok, HttpVersion.Http2, Fields.Empty)) { write { writeText("here") }.let { } }
                            }.value()
                        val transport =
                            TcpConnection.transport(
                                Dial("127.0.0.1", server.port),
                                ClientTls.Plaintext,
                                config = TransportConfig.Default,
                            )
                        val client = connectHttp2(transport, Origin.Http("127.0.0.1", server.port)).value()
                        val head = RequestHead(Method.Get, RequestTarget("/"), HttpVersion.Http2, FieldList(BufferFactory.managed()))
                        val response =
                            client
                                .send(head)
                                .value()
                                .response()
                                .value()
                        val text = StringBuilder()
                        response.body.readEach { text.append(readString()) }
                        response.close()
                        assertEquals("here", text.toString())
                        server.stopAccepting()
                    }
                }
            }
        }
}
