package com.ditchoom.socket.quic.core.demux

import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.core.edge.CoreServer
import com.ditchoom.socket.quic.core.edge.connectCore
import com.ditchoom.socket.quic.core.edge.echoOver
import com.ditchoom.socket.quic.core.edge.openStream
import com.ditchoom.socket.quic.core.loop.LoopSet
import com.ditchoom.socket.quic.core.loop.MAX_DATAGRAM
import com.ditchoom.socket.quic.core.testing.testNetStack
import com.ditchoom.socket.testkit.flight.recordedBlocking
import org.junit.Rule
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * A datagram larger than any the server receives whole reaches its socket: the server loop counts it as truncated and
 * nothing of it reaches the demux or quiche, whose decryption would fail on the cut bytes and read as loss.
 */
class CoreTruncatedDatagramTests {
    @get:Rule
    val noLeak: org.junit.rules.TestRule = NoServerLoopLeft()

    private val loops = LoopSet(1, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aDatagramLargerThanTheLargestIsCountedAsTruncatedAndNeverReachesTheDemux() {
        lateinit var served: CoreServer
        lateinit var loopThreads: List<Thread>
        recordedBlocking {
            // ::1, on lo everywhere: WSL2 routes 127.0.0.1 through a 1,500-byte device that loses these datagrams' fragments.
            withCoreEchoServer(bind = PathKey(6, 0, 0L, 1L)) { server ->
                served = server
                loopThreads = Thread.getAllStackTraces().keys.filter { it.name == SERVER_LOOP_THREAD }
                DatagramChannel.open().use { raw ->
                    // A short header to an unknown connection, were it handed on: the demux would count it as unknown.
                    for (size in listOf(MAX_DATAGRAM + 1, MAX_DATAGRAM + 2_000)) {
                        raw.send(ByteBuffer.wrap(ByteArray(size) { SHORT_HEADER }), InetSocketAddress("::1", server.port))
                    }
                }
                // The socket is read in order: once a client is served, the loop has read both.
                val client = connectCore(server.port, host = "::1", loops = loops)
                try {
                    val payload = Random(1).nextBytes(1_024)
                    assertContentEquals(payload, echoOver(client.connection.openStream(), payload))
                } finally {
                    client.connection.close(QuicError.NoError)
                }
            }
        }
        // The loop is the only writer of its counts: read them once it has ended.
        loopThreads.forEach { it.join(LOOP_ENDS_WITHIN_MILLIS) }
        assertEquals(2L, served.loop.counts.datagramsTruncated, "datagrams larger than the largest")
        assertEquals(0L, served.counts.droppedUnknown, "datagrams the demux found for no connection")
    }

    private companion object {
        const val SHORT_HEADER: Byte = 0x40
        const val LOOP_ENDS_WITHIN_MILLIS = 5_000L
    }
}
