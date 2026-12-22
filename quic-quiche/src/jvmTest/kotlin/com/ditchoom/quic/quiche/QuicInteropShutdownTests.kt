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
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.InetSocketAddress
import java.net.SocketAddress as JavaSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.assertTrue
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
                    interopBaseOptions(),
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
                    val end = withTimeout(30.seconds) { client.awaitEnd() }
                    assertIs<QuicConnectionEnd.ByASide.ByPeerTransport>(end, "the client's connection ended: $end")
                }
            assertIs<QuicServe.Serving<Unit>>(served)
            www.deleteRecursively()
            Unit
        }

    /**
     * The runner reads the server's qlog after it stopped the server, so a qlog quiche had not yet written out is a connection
     * whose last events nobody can see (the gate: "our qlog is truncated, so what we did is unknown"). quiche writes a qlog in
     * 8 KiB pieces and the rest when it frees the connection, so a connection the stop leaves unfreed is cut mid-record. A peer
     * that has stopped answering is such a connection: nothing acknowledges our close.
     */
    @Test
    fun aServerToldToStopLeavesWholeQlogsEvenForAPeerThatStoppedAnswering() =
        recordedBlocking(Dispatchers.IO) {
            val www = Files.createTempDirectory("interop-shutdown-www").toFile()
            val qlogs = Files.createTempDirectory("interop-shutdown-qlog").toFile()
            val previous = System.getProperty("quic.qlog.dir")
            System.setProperty("quic.qlog.dir", qlogs.path)
            val relay = SilenceableRelay()
            try {
                val served =
                    serveQuicOnCore(
                        BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                        platformTlsConfig(),
                        interopBaseOptions(),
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
                        relay.towards(listener.port.number)
                        val peer = candidatesDial(listOf(SocketAddress(IpAddress("127.0.0.1"), Port(relay.port))), "localhost")
                        assertIs<QuicConnect.Connected<QuicConnection>>(
                            connectQuicOnCore(peer, interopBaseOptions(), TransportConfig.Default.leaked(), 30.seconds),
                        )
                        withTimeout(30.seconds) { connected.await() }
                        relay.goSilent()
                        serving.cancelAndJoin()
                    }
                assertIs<QuicServe.Serving<*>>(served)
                val written = qlogs.listFiles().orEmpty().filter { it.name.endsWith(".sqlog") }
                assertTrue(written.isNotEmpty(), "the server wrote no qlog: the diagnostic library is not in use")
                val cut = written.filterNot { it.isWhole() }.map { it.name }
                assertTrue(cut.isEmpty(), "qlogs cut off when the server stopped: $cut")
            } finally {
                relay.close()
                if (previous == null) System.clearProperty("quic.qlog.dir") else System.setProperty("quic.qlog.dir", previous)
                www.deleteRecursively()
                qlogs.deleteRecursively()
            }
        }

    private fun File.isWhole(): Boolean {
        val text = readText()
        return text.isNotEmpty() && text.endsWith("\n")
    }
}

/** A loopback UDP relay between a client and a server; once silent it forwards nothing, like a path that went dead. */
private class SilenceableRelay : AutoCloseable {
    private val front = DatagramChannel.open().bind(InetSocketAddress("127.0.0.1", 0))
    private val back = DatagramChannel.open().bind(InetSocketAddress("127.0.0.1", 0))
    private val silent = AtomicBoolean(false)

    @Volatile private var client: JavaSocketAddress? = null
    val port: Int get() = (front.localAddress as InetSocketAddress).port

    fun towards(serverPort: Int) {
        val server = InetSocketAddress("127.0.0.1", serverPort)
        thread(isDaemon = true, name = "relay-up") {
            val buffer = ByteBuffer.allocate(2048)
            runCatching {
                while (true) {
                    buffer.clear()
                    client = front.receive(buffer)
                    if (silent.get()) continue
                    buffer.flip()
                    back.send(buffer, server)
                }
            }
        }
        thread(isDaemon = true, name = "relay-down") {
            val buffer = ByteBuffer.allocate(2048)
            runCatching {
                while (true) {
                    buffer.clear()
                    back.receive(buffer)
                    val to = client
                    if (silent.get() || to == null) continue
                    buffer.flip()
                    front.send(buffer, to)
                }
            }
        }
    }

    fun goSilent() = silent.set(true)

    override fun close() {
        front.close()
        back.close()
    }
}
