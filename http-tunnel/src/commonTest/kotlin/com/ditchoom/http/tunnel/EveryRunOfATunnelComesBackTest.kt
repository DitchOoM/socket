package com.ditchoom.http.tunnel

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Authority
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.ProtocolName
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Scheme
import com.ditchoom.http.Status
import com.ditchoom.http.h2.ExtendedConnectUse
import com.ditchoom.http.h2.H2ServerSettings
import com.ditchoom.http.h2.server.Http2ServerExchange
import com.ditchoom.http.h2.server.bindHttp2
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.servedBy
import com.ditchoom.http.serving.withHttp2
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.leakkit.Reader
import com.ditchoom.leakkit.everyRunComesBack
import com.ditchoom.leakkit.everyRunTest
import com.ditchoom.leakkit.mayThrow
import com.ditchoom.sansio.Fields
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.bindTcp
import com.ditchoom.tcp.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertIs

/** The rows of `:http`'s `EveryRunComesBackTest` for a tunnel's stream: a WebSocket upgrade, the same over HTTP/2, and one that is refused. */
class EveryRunOfATunnelComesBackTest {
    private val text = "0123456789".repeat(40)

    private val loopback = BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral)

    private suspend fun ConnectionScope.http2(onRequest: suspend Http2ServerExchange.() -> Responded): Port =
        bindHttp2(
            loopback,
            ServerTls.Plaintext,
            HttpServerOptions.Default.withHttp2(H2ServerSettings.Default.withExtendedConnect(ExtendedConnectUse.On)),
        ).servedBy(onRequest).fold({
            it.port
        }, { error("$it") })

    private fun upgrade(port: Port) =
        TunnelRequest.Upgrade(Authority("127.0.0.1:${port.number}"), RequestTarget("/chat"), ProtocolName.WebSocket, Scheme.Http)

    private fun link(port: Port) = TcpConnection.transport(Dial("127.0.0.1", port), ClientTls.Plaintext, config = TransportConfig.Default)

    /** Opens a tunnel by [opener] to [port] twice, reads it as [r], and ends it at once. */
    private suspend fun tunnels(
        port: Port,
        r: Reader,
        opener: (CoroutineScope) -> TunnelOpener,
    ) = repeat(2) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val stream = assertIs<TunnelOpen.Opened>(opener(scope).open(upgrade(port))).stream
            stream.write { writeText(text) }.let { }
            mayThrow { r.read(stream) }
            stream.abort()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aTunnelOverHttp2HoweverEachSideReadsIt() =
        everyRunTest {
            for (r in Reader.entries) {
                everyRunComesBack("h2 tunnel $r") { owner ->
                    val port =
                        owner.http2 {
                            val tunnel = acceptTunnel().fold({ it }, { error("$it") })
                            tunnel.write { writeText(text) }.let { }
                            tunnel.closeWrite().let { }
                            // A tunnel has no end of its own before the client's: only the ways that do not wait for one.
                            if (r != Reader.KeepsAndCloses && r != Reader.ReadsAll) r.read(tunnel)
                            tunnel.close()
                            tunnel.ended()
                        }
                    tunnels(port, r) { Http2Tunnels(link(port), it) }
                }
            }
        }

    @Test
    fun aTunnelOverHttp11HoweverItIsRead() =
        everyRunTest {
            for (r in Reader.entries) {
                everyRunComesBack("h1 tunnel $r") { owner ->
                    val listener = owner.bindTcp(loopback, ServerTls.Plaintext).fold({ it }, { error("$it") })
                    CoroutineScope(Dispatchers.Default).launch {
                        listener.serve {
                            var asked = ""
                            readEach {
                                val before = asked
                                asked += readString()
                                if ("\r\n\r\n" !in before && "\r\n\r\n" in asked) {
                                    // The tunnel's first bytes come with the head, so the piece is a part of the head's chunk.
                                    val head = "HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\n"
                                    this@serve.write { writeText(head + text) }.let { }
                                    this@serve.closeWrite().let { }
                                }
                            }.let { }
                        }
                    }
                    tunnels(listener.port, r) { Http1Tunnels(link(listener.port), it) }
                }
            }
        }

    @Test
    fun aTunnelThatIsRefused() =
        everyRunTest {
            everyRunComesBack("h2 tunnel refused") { owner ->
                val port =
                    owner.http2 {
                        respond(
                            ResponseHead(Status.Forbidden, HttpVersion.Http2, Fields.Empty),
                        ) { write { writeText(text) }.let { } }
                    }
                repeat(3) {
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                    try {
                        val refused = assertIs<TunnelOpen.Refused>(Http2Tunnels(link(port), scope).open(upgrade(port)))
                        // The refusal's head is the caller's.
                        assertIs<FieldList>(assertIs<TunnelRefusal.Declined>(refused.why).head.fields).release()
                    } finally {
                        scope.cancel()
                    }
                }
            }
        }
}
