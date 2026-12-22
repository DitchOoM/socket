package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.edge.connectCore
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.ReceiveBatchResult
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test

/** Datagrams that are no QUIC, or nearly QUIC: each is dropped or answered by itself, and the server serves on. The draws come from one seed. */
class MalformedDatagramsServerTests {
    @Test
    fun aServerServesOnAfterDatagramsThatAreAlmostQuic() =
        recordedBlocking {
            lateinit var counted: Counting
            withCoreEchoServer(wrapIo = { Counting(it).also { io -> counted = io } }) { server ->
                val to = InetSocketAddress("127.0.0.1", server.port)
                val random = Random(SEED)
                val seeds = List(4) { aFirstDatagram() }
                DatagramChannel.open().use { sender ->
                    sender.bind(InetSocketAddress("127.0.0.1", 0))
                    repeat(BATCHES) {
                        // A batch at a time, so that the socket's buffer drops none and every variant is read.
                        val read = counted.after(BATCH)
                        repeat(BATCH) { sender.send(ByteBuffer.wrap(variant(random, seeds.random(random))), to) }
                        read.await()
                    }
                }
                connectCore(server.port).connection.closeNow(QuicError.NoError)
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

    /** The server's socket, and when it has read so many datagrams more. */
    private class Counting(
        private val real: DatagramBatchIo,
    ) : DatagramBatchIo by real {
        private val total = AtomicInteger(0)

        @Volatile
        private var wanted = Wanted(Int.MAX_VALUE, CompletableDeferred())

        private class Wanted(
            val total: Int,
            val reached: CompletableDeferred<Unit>,
        )

        fun after(more: Int): CompletableDeferred<Unit> = Wanted(total.get() + more, CompletableDeferred()).also { wanted = it }.reached

        override fun receive(into: ReceiveBatch): ReceiveBatchResult {
            val result = real.receive(into)
            val now = wanted
            if (total.addAndGet(into.count) >= now.total) now.reached.complete(Unit)
            return result
        }
    }

    /** The first datagram of a client whose dial is given up once it is out. */
    private suspend fun aFirstDatagram(): ByteArray =
        coroutineScope {
            DatagramChannel.open().use { silent ->
                silent.bind(InetSocketAddress("127.0.0.1", 0))
                val port = (silent.localAddress as InetSocketAddress).port
                val client = async(Dispatchers.Default) { runCatching { connectCore(port) } }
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
