package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.edge.CoreServer
import com.ditchoom.quic.quiche.core.edge.connectCore
import com.ditchoom.quic.quiche.core.edge.echoOver
import com.ditchoom.quic.quiche.core.edge.openStream
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.loop.MAX_DATAGRAM
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.testkit.flight.recordedBlocking
import org.junit.Rule
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A datagram larger than any the server receives whole reaches its socket: the server loop counts it as truncated and
 * nothing of it reaches the demux or quiche, whose decryption would fail on the cut bytes and read as loss.
 */
class CoreTruncatedDatagramTests {
    @get:Rule
    val noLeak: org.junit.rules.TestRule = NoServerLoopLeft()

    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aDatagramLargerThanTheLargestIsCountedAsTruncatedAndNeverReachesTheDemux() {
        lateinit var served: CoreServer
        lateinit var loopThreads: List<Thread>
        var unknownBeforeTeardown = -1L
        recordedBlocking {
            // ::1, on lo everywhere: WSL2 routes 127.0.0.1 through a 1,500-byte device that loses these datagrams' fragments.
            withCoreEchoServer(realClock, bind = PathKey(6, 0, 0L, 1L)) { server ->
                served = server
                loopThreads = Thread.getAllStackTraces().keys.filter { it.name == SERVER_LOOP_THREAD }
                DatagramChannel.open().use { raw ->
                    // A short header to an unknown connection, were it handed on: the demux would count it as unknown.
                    for (size in listOf(MAX_DATAGRAM + 1, MAX_DATAGRAM + 2_000)) {
                        raw.send(ByteBuffer.wrap(ByteArray(size) { SHORT_HEADER }), InetSocketAddress("::1", server.port))
                    }
                }
                // The socket is read in order: once a client is served, the loop has read both.
                val client = connectCore(realClock, server.port, host = "::1", loops = loops)
                try {
                    val payload = Random(1).nextBytes(1_024)
                    assertContentEquals(payload, echoOver(client.connection.openStream(), payload))
                    // Counted here, before the client's own teardown: its CONNECTION_CLOSE is sent more than once (CI run
                    // 48760368882 saw one 38-byte close handed to the socket five times), and a copy that reaches the server
                    // after its connection ended is an unknown short header, which is that traffic's and not these two's.
                    unknownBeforeTeardown = server.counts.droppedUnknown
                } finally {
                    client.connection.close(QuicError.NoError)
                }
            }
        }
        // The loop is the only writer of its counts: read them once it has ended.
        loopThreads.forEach { it.join(LOOP_ENDS_WITHIN_MILLIS) }
        assertEquals(2L, served.loop.counts.datagramsTruncated, "datagrams larger than the largest")
        assertEquals(0L, unknownBeforeTeardown, "datagrams the demux found for no connection while the two were read")
    }

    private companion object {
        const val SHORT_HEADER: Byte = 0x40
        const val LOOP_ENDS_WITHIN_MILLIS = 5_000L
    }
}
