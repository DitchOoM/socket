@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.datagram.receiveEach
import com.ditchoom.io.testkit.contract.negotiated
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.ALLOCATION_SAMPLE
import com.ditchoom.quic.quiche.core.testing.DatagramEchoes
import com.ditchoom.quic.quiche.core.testing.PerfGates
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.allocationSamples
import com.ditchoom.quic.quiche.core.testing.cleanWindow
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

private val realClock = RealClock(RealTime.Cost)

/**
 * A lent server with [PEERS] live peers converts each peer's address once in each direction: what its loop allocates under
 * the lookups (JFR allocation samples on the server's loop thread with a [ReplyAddresses] or a `PeerKeys` frame) is held to [GATE] per
 * datagram echo, with every peer echoing in turn.
 */
class CoreLentServerPeersAllocationTests {
    @Test
    fun aLentServerWithThirtyTwoPeersConvertsNoAddressPerDatagram() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreLentServerPeersAllocationTests::class) {
                coroutineScope {
                    val on = coreTestOptions.withDatagrams(DatagramSupport.Enabled()).withSessionStore(QuicSessionStore.NotKept)
                    val demux = CoroutineScope(coroutineContext + Dispatchers.Default)
                    val shared =
                        UdpSocket
                            .bind(
                                BindTo.at(IpAddress(LENT_LOOPBACK), LocalPort.Ephemeral),
                                bufferFactory = BufferPool.io,
                            ).shareQuic(demux)
                    val listener =
                        assertIs<QuicServe.Serving<QuicListener<QuicConnection>>>(
                            serveQuicOnCore(shared.quic, platformTlsConfig(), on.forServer()),
                        ).value
                    val echoing =
                        launch(Dispatchers.Default) {
                            listener.serve {
                                val c = this
                                val datagrams = c.datagrams.negotiated()
                                datagrams.receiveEach { datagrams.send(it.unguarded()) }
                            }
                        }
                    val loops = LoopSet(1, clock = realClock, stack = testNetStack)
                    var echoes = emptyList<DatagramEchoes>()
                    try {
                        val clients = List(PEERS) { connectCore(realClock, shared.localAddress.port.number, loops = loops, options = on) }
                        val channels = clients.map { it.connection.datagramChannel() }
                        echoes = channels.map { DatagramEchoes(it, PAYLOAD) }
                        repeat(WARM_UP) { for (e in echoes) e.echo() }
                        val measured =
                            cleanWindow(echoes) {
                                val recording = jdk.jfr.Recording()
                                recording.enable(ALLOCATION_SAMPLE).with("throttle", "off").withStackTrace()
                                recording.start()
                                val from = Instant.now()
                                repeat(MEASURED) { for (e in echoes) e.echo() }
                                recording.stop()
                                val dump = Files.createTempFile("core-lent-peers", ".jfr")
                                recording.dump(dump)
                                recording.close()
                                val inBook =
                                    allocationSamples(dump) { it == SERVER_THREAD }
                                        .filter { it.startTime >= from }
                                        .filter { e ->
                                            e.stackTrace
                                                ?.frames
                                                .orEmpty()
                                                .any {
                                                    val type = it.method.type.name
                                                    type.endsWith(".ReplyAddresses") || type.endsWith(".PeerKeys")
                                                }
                                        }.sumOf { it.getLong("weight") }
                                        .toDouble() / (MEASURED * PEERS)
                                Files.delete(dump)
                                inBook
                            }
                        val inBook = measured.value
                        println("[core lent server, $PEERS peers] ${measured.discarded} measured windows discarded")
                        println("[core lent server, $PEERS peers] the lookups allocate %.1f B/datagram echo".format(inBook))
                        PerfGates.record(
                            CoreLentServerPeersAllocationTests::class.java,
                            "lent-server-peers",
                            "book-bytes",
                            inBook,
                            GATE,
                            "B-per-echo",
                        )
                        assertTrue(
                            inBook <= GATE,
                            "the peer book of a lent server with $PEERS peers: %.1f B/echo (gate %.0f)".format(inBook, GATE),
                        )
                        for (c in clients) c.connection.closeNow(QuicError.NoError)
                    } finally {
                        echoes.forEach { it.close() }
                        loops.close()
                        echoing.cancel()
                        listener.closeAll()
                        shared.close()
                    }
                }
            }
        }

    private companion object {
        const val PEERS = 32
        const val PAYLOAD = 64
        const val WARM_UP = 20
        const val MEASURED = 100

        /** No conversion per datagram, with room for one sample's weight spread over the run. */
        const val GATE = 8.0
    }
}
