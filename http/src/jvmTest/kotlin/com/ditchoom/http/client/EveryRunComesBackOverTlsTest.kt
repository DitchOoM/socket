package com.ditchoom.http.client

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.writeText
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.Url
import com.ditchoom.http.h2.server.Http2Security
import com.ditchoom.http.h2.server.bindHttp2
import com.ditchoom.io.write
import com.ditchoom.leakkit.Reader
import com.ditchoom.leakkit.everyRunComesBack
import com.ditchoom.leakkit.everyRunTest
import com.ditchoom.leakkit.mayThrow
import com.ditchoom.sansio.Fields
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.TlsServerConfig
import kotlin.test.Test

/** The rows of `EveryRunComesBackTest` where the pieces are the plaintext of TLS records: both sides of HTTP/2, read in each way. */
class EveryRunComesBackOverTlsTest {
    private val text = "0123456789".repeat(40)

    @Test
    fun bothSidesOfHttp2HoweverTheyReadTheirBodies() =
        everyRunTest {
            for (r in Reader.entries) {
                everyRunComesBack("h2 over TLS $r") { owner ->
                    val server =
                        owner
                            .bindHttp2(
                                Http2Security.Tls(TlsServerConfig.of(ClientOverTlsTest.identity())),
                                BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                            ) {
                                r.read(request.body)
                                respond(ResponseHead(Status.Ok, HttpVersion.Http2, Fields.Empty)) { write { writeText(text) }.let { } }
                            }.fold({ it }, { error("$it") })
                    val http = owner.httpClient(HttpSettings.Default.withTls(TlsConfig.Insecure))
                    val url = Url.Https(Origin.Https("127.0.0.1", server.port.number), RequestTarget("/x"))
                    repeat(3) { mayThrow { http.get(url) { r.read(body) }.let { } } }
                }
            }
        }
}
