package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.edge.connectCore
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import kotlin.random.Random
import kotlin.test.Test

private val realClock = RealClock(RealTime.LoopbackSocket)

/** Datagrams that are no QUIC, or nearly QUIC: each is dropped or answered by itself, and the server serves on. The draws come from one seed. */
class MalformedDatagramsServerTests {
    @Test
    fun aServerServesOnAfterDatagramsThatAreAlmostQuic() =
        recordedBlocking {
            withCoreEchoServer(realClock) { server ->
                val to = InetSocketAddress("127.0.0.1", server.port)
                val random = Random(SEED)
                val seeds = List(4) { aFirstDatagram() }
                DatagramChannel.open().use { sender ->
                    Asker(to).use { asker ->
                        sender.bind(InetSocketAddress("127.0.0.1", 0))
                        repeat(BATCHES) {
                            // A batch at a time, so that the socket's buffer drops none and every variant is read.
                            repeat(BATCH) { sender.send(ByteBuffer.wrap(variant(random, seeds.random(random))), to) }
                            withContext(Dispatchers.IO) { asker.ask() }
                        }
                    }
                }
                connectCore(realClock, server.port, loops = realClock.loops).connection.closeNow(QuicError.NoError)
            }
        }

    private fun variant(
        random: Random,
        seed: ByteArray,
    ): ByteArray =
        when (random.nextInt(6)) {
            0 -> random.nextBytes(random.nextInt(1, 1_500))
            1 -> seed.copyOf(random.nextInt(1, seed.size + 1))
            2 -> seed.copyOf().also { it[0] = random.nextInt().toByte() }
            // The version and the connection ids' lengths are in the first bytes of a long header.
            3 -> seed.copyOf().also { it[random.nextInt(24)] = EDGES[random.nextInt(EDGES.size)] }
            4 -> seed.copyOf().also { bytes -> repeat(3) { bytes[random.nextInt(bytes.size)] = random.nextInt().toByte() } }
            else -> seed.copyOf().also { bytes -> for (i in random.nextInt(64) until bytes.size) bytes[i] = random.nextInt().toByte() }
        }

    /** Asks for a version nobody speaks, which a server always answers. Its socket is one queue: with the answer, all that was sent before is read. */
    private class Asker(
        to: InetSocketAddress,
    ) : AutoCloseable {
        private val socket = DatagramSocket(InetSocketAddress("127.0.0.1", 0)).apply { soTimeout = 30_000 }
        private val question = DatagramPacket(unknownVersion(), UNKNOWN_VERSION_BYTES, to)

        fun ask() {
            socket.send(question)
            socket.receive(DatagramPacket(ByteArray(UNKNOWN_VERSION_BYTES), UNKNOWN_VERSION_BYTES))
        }

        override fun close() = socket.close()

        private fun unknownVersion(): ByteArray =
            ByteBuffer
                .allocate(UNKNOWN_VERSION_BYTES)
                .put(0xC0.toByte())
                .putInt(0x1A2A3A4A)
                .put(8)
                .putLong(1L)
                .put(8)
                .putLong(2L)
                .array()

        private companion object {
            const val UNKNOWN_VERSION_BYTES = 1_200
        }
    }

    /** The first datagram of a client whose dial is given up once it is out. */
    private suspend fun aFirstDatagram(): ByteArray =
        coroutineScope {
            DatagramChannel.open().use { silent ->
                silent.bind(InetSocketAddress("127.0.0.1", 0))
                val port = (silent.localAddress as InetSocketAddress).port
                val client = async(Dispatchers.Default) { runCatching { connectCore(realClock, port, loops = realClock.loops) } }
                val first = ByteBuffer.allocate(65_535)
                withContext(Dispatchers.IO) { silent.receive(first) }
                client.cancelAndJoin()
                ByteArray(first.flip().remaining()).also { first.get(it) }
            }
        }

    private companion object {
        const val SEED = 20_261_222
        const val BATCHES = 200
        const val BATCH = 50
        val EDGES = byteArrayOf(0, 1, 20, 21, 0x7F, -128, -1)
    }
}
