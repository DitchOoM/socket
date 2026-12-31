@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.tunnel

import com.ditchoom.address.Dial
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Authority
import com.ditchoom.http.ProtocolName
import com.ditchoom.http.RequestTarget
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.transport
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * The tunnels against a real Node server on loopback, over this library's own TCP transport: an HTTP/1.1 Upgrade (RFC 9110
 * section 7.8) answered by Node's `http` server, and an HTTP/2 extended CONNECT (RFC 8441) against Node's `http2` server with
 * `enableConnectProtocol` on, and refused where it is off. Each case is skipped, by name, where `node` is not on the path;
 * nothing leaves the machine.
 */
class NodeInteropTests {
    private var server: Process? = null

    private fun nodeFound(): Boolean =
        try {
            val probe = ProcessBuilder("node", "--version").redirectErrorStream(true).start()
            probe.waitFor(10, TimeUnit.SECONDS) && probe.exitValue() == 0
        } catch (_: java.io.IOException) {
            false
        }

    // Starts `node -e script`, which prints its port on its first line, and answers it.
    private fun serve(script: String): Int {
        assumeTrue("node is not on the path: the Node interop cases are skipped", nodeFound())
        val process = ProcessBuilder("node", "-e", script).redirectErrorStream(true).start()
        server = process
        return BufferedReader(InputStreamReader(process.inputStream)).readLine().trim().toInt()
    }

    @AfterTest
    fun stopServer() {
        server?.destroy()
        server?.waitFor(10, TimeUnit.SECONDS)
    }

    private fun transport(port: Int) =
        TcpConnection.transport(Dial("127.0.0.1", port), ClientTls.Plaintext, config = TransportConfig.Default.leaked())

    @Test
    fun anHttp1UpgradeAgainstNodeOpensATunnelThatEchoes() =
        runBlocking {
            val port =
                serve(
                    """
                    const http = require('http');
                    const srv = http.createServer((req, res) => { res.writeHead(426); res.end(); });
                    srv.on('upgrade', (req, socket) => {
                      socket.write('HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: ' + req.headers.upgrade + '\r\n\r\n');
                      socket.on('data', d => socket.write(d));
                      socket.on('end', () => socket.end());
                      socket.on('error', () => {});
                    });
                    srv.listen(0, '127.0.0.1', () => console.log(srv.address().port));
                    """.trimIndent(),
                )
            val scope = CoroutineScope(Job() + Dispatchers.Default)
            withTimeout(30.seconds) {
                val tunnels = Http1Tunnels(transport(port), scope)
                val open = tunnels.open(TunnelRequest.Upgrade(Authority("localhost:$port"), RequestTarget("/echo"), ProtocolName.WebSocket))
                val stream = assertIs<TunnelOpen.Opened>(open).stream
                stream.write { writeText("hello over h1") }.fold({ }, { throw AssertionError("write failed: $it") })
                val echoed = stream.read(atLeast = "hello over h1".length) { readString() }.fold({ it }, { throw AssertionError("$it") })
                assertEquals("hello over h1", echoed)
                stream.abort()
            }
            scope.coroutineContext[Job]!!.cancelAndJoin()
        }

    @Test
    fun anHttp1ServerThatDoesNotUpgradeAnswersADeclinedRefusalWithItsStatus() =
        runBlocking {
            val port =
                serve(
                    """
                    const http = require('http');
                    const srv = http.createServer((req, res) => { res.writeHead(426, {'upgrade': 'websocket'}); res.end(); });
                    srv.listen(0, '127.0.0.1', () => console.log(srv.address().port));
                    """.trimIndent(),
                )
            val scope = CoroutineScope(Job() + Dispatchers.Default)
            withTimeout(30.seconds) {
                val tunnels = Http1Tunnels(transport(port), scope)
                val open = tunnels.open(TunnelRequest.Upgrade(Authority("localhost:$port"), RequestTarget("/"), ProtocolName.WebSocket))
                val refused = assertIs<TunnelOpen.Refused>(open)
                val declined = assertIs<TunnelRefusal.Declined>(refused.why)
                assertEquals(426, declined.head.status.code)
                (declined.head.fields as? com.ditchoom.http.FieldList)?.release() // the refusal's head is the caller's
            }
            scope.coroutineContext[Job]!!.cancelAndJoin()
        }

    private fun http2Server(enable: Boolean): Int =
        serve(
            """
            const http2 = require('http2');
            const srv = http2.createServer({ settings: { enableConnectProtocol: $enable } });
            srv.on('stream', (stream, headers) => {
              if (headers[':method'] === 'CONNECT' && headers[':protocol'] === 'websocket') {
                stream.respond({ ':status': 200 });
                stream.on('data', d => stream.write(d));
                stream.on('end', () => stream.end());
              } else {
                stream.respond({ ':status': 404 });
                stream.end();
              }
            });
            srv.listen(0, '127.0.0.1', () => console.log(srv.address().port));
            """.trimIndent(),
        )

    @Test
    fun anHttp2ExtendedConnectAgainstNodeOpensATunnelThatEchoesAndHalfCloses() =
        runBlocking {
            val port = http2Server(enable = true)
            val scope = CoroutineScope(Job() + Dispatchers.Default)
            withTimeout(30.seconds) {
                val tunnels = Http2Tunnels(transport(port), scope)
                val open =
                    tunnels.open(
                        TunnelRequest.Upgrade(
                            Authority("localhost:$port"),
                            RequestTarget("/chat"),
                            ProtocolName.WebSocket,
                            com.ditchoom.http.Scheme.Http,
                        ),
                    )
                val stream = assertIs<TunnelOpen.Opened>(open).stream
                stream.write { writeText("hello over h2") }.fold({ }, { throw AssertionError("write failed: $it") })
                val echoed = stream.read(atLeast = "hello over h2".length) { readString() }.fold({ it }, { throw AssertionError("$it") })
                assertEquals("hello over h2", echoed)
                // RFC 8441 section 4: END_STREAM is our finish; Node ends its side in answer, and the read says so.
                stream.closeWrite().fold({ }, { throw AssertionError("closeWrite failed: $it") })
                val end = stream.readEach { }
                assertEquals(com.ditchoom.outcome.End.PeerFinished, end)
                stream.abort() // both directions are over: the stream's own memory goes back
                tunnels.close()
            }
            scope.coroutineContext[Job]!!.cancelAndJoin()
        }

    @Test
    fun twoHttp2TunnelsShareOneConnectionAndOneEndingLeavesTheOtherRunning() =
        runBlocking {
            val port = http2Server(enable = true)
            val scope = CoroutineScope(Job() + Dispatchers.Default)
            withTimeout(30.seconds) {
                val tunnels = Http2Tunnels(transport(port), scope)
                val request =
                    TunnelRequest.Upgrade(
                        Authority("localhost:$port"),
                        RequestTarget("/chat"),
                        ProtocolName.WebSocket,
                        com.ditchoom.http.Scheme.Http,
                    )
                val first = assertIs<TunnelOpen.Opened>(tunnels.open(request)).stream
                val second = assertIs<TunnelOpen.Opened>(tunnels.open(request)).stream
                first.write { writeText("one") }.fold({ }, { throw AssertionError("$it") })
                second.write { writeText("two") }.fold({ }, { throw AssertionError("$it") })
                assertEquals("one", first.read(atLeast = 3) { readString() }.fold({ it }, { throw AssertionError("$it") }))
                assertEquals("two", second.read(atLeast = 3) { readString() }.fold({ it }, { throw AssertionError("$it") }))
                // RST_STREAM(CANCEL) on one stream (RFC 9113 section 6.4) touches no other.
                first.abort()
                second.write { writeText("again") }.fold({ }, { throw AssertionError("$it") })
                assertEquals("again", second.read(atLeast = 5) { readString() }.fold({ it }, { throw AssertionError("$it") }))
                second.abort()
                tunnels.close()
            }
            scope.coroutineContext[Job]!!.cancelAndJoin()
        }

    @Test
    fun anHttp2ServerThatDidNotEnableExtendedConnectIsRefusedBeforeAnythingIsSent() =
        runBlocking {
            val port = http2Server(enable = false)
            val scope = CoroutineScope(Job() + Dispatchers.Default)
            withTimeout(30.seconds) {
                val tunnels = Http2Tunnels(transport(port), scope)
                val open = tunnels.open(TunnelRequest.Upgrade(Authority("localhost:$port"), RequestTarget("/chat"), ProtocolName.WebSocket))
                assertEquals(TunnelRefusal.ExtendedConnectNotEnabled, assertIs<TunnelOpen.Refused>(open).why)
                tunnels.close()
            }
            scope.coroutineContext[Job]!!.cancelAndJoin()
        }
}
