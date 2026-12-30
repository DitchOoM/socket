package com.ditchoom.quic.quiche

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.leakkit.leaked
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * The interop server is stopped by the runner's SIGTERM, which cancels every connection it serves. A connection the
 * server is told to stop serving ends with NO_ERROR: no handler failed, and the interop gate reads an application error
 * of ours as our fault (quic-interop-verdict.py, "close"), which it blamed for a peer that had given up on a lost response.
 */
class QuicInteropShutdownTests {
    @Test
    fun aServerToldToStopEndsItsConnectionsWithNoError() =
        recordedBlocking(Dispatchers.IO) {
            val www = Files.createTempDirectory("interop-shutdown").toFile()
            val served =
                serveQuicOnCore(
                    BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                    platformTlsConfig(),
                    interopBaseOptions().forServer(),
                    memory = leakedMemory(),
                ) { listener ->
                    val connected = CompletableDeferred<Unit>()
                    val serving =
                        launch {
                            listener.serve {
                                val connection = this
                                connected.complete(Unit)
                                serveInteropConnection(connection, www)
                            }
                        }
                    val peer =
                        candidatesDial(
                            listOf(SocketAddress(IpAddress("127.0.0.1"), Port(listener.port.number))),
                            "localhost",
                        )
                    val client =
                        assertIs<QuicConnect.Connected<QuicConnection>>(
                            connectQuicOnCore(peer, interopBaseOptions(), TransportConfig.Default.leaked(), 30.seconds),
                        ).value
                    withTimeout(30.seconds) { connected.await() }
                    serving.cancelAndJoin()
                    val end = withTimeout(30.seconds) { client.awaitQuicEnd() }
                    assertIs<QuicConnectionEnd.Closed.ByPeer.Protocol>(end, "the client's connection ended: $end")
                }
            assertIs<QuicServe.Serving<Unit>>(served)
            www.deleteRecursively()
            Unit
        }
}
