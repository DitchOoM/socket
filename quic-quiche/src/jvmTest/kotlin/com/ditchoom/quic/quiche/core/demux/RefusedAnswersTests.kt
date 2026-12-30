package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.io.Deadline
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.from
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.edge.connectCore
import com.ditchoom.quic.quiche.core.edge.coreServe
import com.ditchoom.quic.quiche.core.edge.coreTestOptions
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.ready.jdkStackOfThisRuntime
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.withPort
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/** A refused datagram is that datagram's, however many are refused in a row: a server's socket goes on and the next client is served. */
class RefusedAnswersTests {
    @Test
    fun aServerOnThisHostsStackServesOnAfterRefusedAnswers() = servesOn(testNetStack) { anUnknownVersion() }

    @Test
    fun aServerOnTheJdkStackServesOnAfterRefusedAnswers() = servesOn(jdkStackOfThisRuntime()) { anUnknownVersion() }

    @Test
    fun aServerOnThisHostsStackServesOnAfterRefusedHandshakes() = servesOn(testNetStack) { aFirstDatagram() }

    @Test
    fun aServerOnTheJdkStackServesOnAfterRefusedHandshakes() = servesOn(jdkStackOfThisRuntime()) { aFirstDatagram() }

    private fun servesOn(
        stack: NetStack,
        datagram: suspend () -> ByteBuffer,
    ) = recordedBlocking {
        DatagramChannel.open().use { sender ->
            sender.bind(InetSocketAddress("127.0.0.1", 0))
            val senderPort = (sender.localAddress as InetSocketAddress).port
            val server =
                coreServe(
                    mismatch = MismatchResponse.Fail,
                    bind = wildcardV4(),
                    tls = platformTlsConfig(),
                    options = coreTestOptions.forServer(),
                    factory = leakedMemory(),
                    api = platformQuicheApi(),
                    readPolicy = Deadline.Within(10.seconds),
                    writePolicy = Deadline.Within(10.seconds),
                    wrapIo = { FromPortZero(it, senderPort) },
                    stack = stack,
                    config = ServerConfig(clocks = realClock.clocks),
                    clock = realClock,
                )
            try {
                val to = InetSocketAddress("127.0.0.1", server.port)
                // Each is owed an answer, which the system refuses. They are in the socket's queue before the client's first datagram.
                repeat(DATAGRAMS) { sender.send(datagram(), to) }
                connectCore(realClock, server.port, loops = realClock.loops).connection.closeNow(QuicError.NoError)
            } finally {
                server.close()
            }
        }
    }

    /** The server's own socket, on which what [senderPort] sent is read as from port 0, which the system does not send to. */
    private class FromPortZero(
        private val real: EndpointLinks,
        private val senderPort: Int,
    ) : EndpointLinks by real {
        override fun receive(
            ticket: SocketTicket,
            into: ReceiveBatch,
        ): ReceiveResult {
            val result = real.receive(ticket, into)
            for (i in 0 until into.count) {
                val from = into.fromAt(i)
                if (from.port == senderPort) into.from(i, from.withPort(0))
            }
            return result
        }
    }

    /** A long header of a version nobody speaks, as large as a client's first datagram: what a server answers with the versions it does speak. */
    private fun anUnknownVersion(): ByteBuffer {
        val datagram = ByteBuffer.allocate(1_200)
        datagram.put(0xC0.toByte()).putInt(0x1A2A3A4A)
        datagram.put(8).putLong(1L)
        datagram.put(8).putLong(2L)
        return datagram.clear()
    }

    /** The first datagram of a client whose dial is given up once it is out. */
    private suspend fun aFirstDatagram(): ByteBuffer =
        coroutineScope {
            DatagramChannel.open().use { silent ->
                silent.bind(InetSocketAddress("127.0.0.1", 0))
                val port = (silent.localAddress as InetSocketAddress).port
                val client = async(Dispatchers.Default) { runCatching { connectCore(realClock, port, loops = realClock.loops) } }
                val first = ByteBuffer.allocate(MAX_DATAGRAM)
                withContext(Dispatchers.IO) { silent.receive(first) }
                client.cancelAndJoin()
                first.flip()
            }
        }

    private companion object {
        const val MAX_DATAGRAM = 65_535

        const val DATAGRAMS = 24
    }
}
