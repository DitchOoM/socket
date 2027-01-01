@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.tunnel

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Responded
import com.ditchoom.http.h2.ExtendedConnectUse
import com.ditchoom.http.h2.H2ServerSettings
import com.ditchoom.http.h2.server.Http2ServerExchange
import com.ditchoom.http.h2.server.bindHttp2
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.servedBy
import com.ditchoom.http.serving.withHttp2
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.tcp.ServerTls
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A real Node `http2` client (RFC 8441: `enableConnectProtocol` is read from the server's SETTINGS) against OUR server's `acceptTunnel`,
 * on loopback. The other direction (our client, Node's server) is [NodeInteropTests]. Skipped, by name, where `node` is not on the path.
 */
class NodeClientInteropTests {
    private fun nodeFound(): Boolean =
        try {
            val probe = ProcessBuilder("node", "--version").redirectErrorStream(true).start()
            probe.waitFor(10, TimeUnit.SECONDS) && probe.exitValue() == 0
        } catch (_: java.io.IOException) {
            false
        }

    private val client =
        """
        const http2 = require('http2');
        const port = process.argv[1];
        const c = http2.connect('http://127.0.0.1:' + port);
        c.on('error', e => { console.log('ERR ' + e.message); process.exit(2); });
        let started = false;
        c.on('remoteSettings', s => {
          if (started) return;
          started = true;
          if (!s.enableConnectProtocol) { console.log('NOT-ENABLED'); c.close(); return; }
          const st = c.request({ ':method': 'CONNECT', ':protocol': 'websocket', ':scheme': 'http', ':path': '/chat', ':authority': '127.0.0.1:' + port });
          let got = '';
          st.on('response', h => { console.log('STATUS ' + h[':status']); st.write('hello from node'); });
          st.on('data', d => { got += d; if (got === 'hello from node') { console.log('ECHO ' + got); st.end(); } });
          st.on('end', () => { console.log('END'); c.close(); });
          st.on('error', e => { console.log('STREAM-ERR ' + e.code); });
        });
        c.on('close', () => process.exit(0));
        """.trimIndent()

    private suspend fun runNodeAgainst(settings: H2ServerSettings): List<String> {
        assumeTrue("node is not on the path: the Node interop cases are skipped", nodeFound())
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.leaked())
        val handler: suspend Http2ServerExchange.() -> Responded = {
            serveTunnel {
                readEach {
                    write {
                        writeText(
                            readString(),
                        )
                    }.let { }
                }
            }
        }
        val server =
            owner
                .bindHttp2(
                    BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                    ServerTls.Plaintext,
                    HttpServerOptions.Default.withHttp2(settings),
                ).servedBy(handler)
                .fold({
                    it
                }, { throw AssertionError("bind failed: $it") })
        val process = ProcessBuilder("node", "-e", client, "${server.port}").redirectErrorStream(true).start()
        try {
            return withContext(Dispatchers.IO) {
                val lines = process.inputStream.bufferedReader().readLines()
                assertTrue(process.waitFor(30, TimeUnit.SECONDS), "node did not end")
                lines
            }
        } finally {
            process.destroy()
            owner.shutdown(Shutdown.Immediate).let { }
        }
    }

    @Test
    fun aNodeClientOpensAnExtendedConnectTunnelOnOurServerThatEchoesAndHalfCloses() =
        runBlocking {
            withTimeout(60.seconds) {
                val lines = runNodeAgainst(H2ServerSettings.Default.withExtendedConnect(ExtendedConnectUse.On))
                assertEquals(listOf("STATUS 200", "ECHO hello from node", "END"), lines)
            }
        }

    @Test
    fun aNodeClientSeesNoEnableConnectProtocolFromOurServerThatLeftItOff() =
        runBlocking {
            withTimeout(60.seconds) {
                assertEquals(listOf("NOT-ENABLED"), runNodeAgainst(H2ServerSettings.Default))
            }
        }
}
