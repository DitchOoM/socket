package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.leakkit.leaked
import com.ditchoom.testshared.longestRowOfReads
import com.ditchoom.transport.IoTuning
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A reader that always finds bytes, or a writer that always finds room, shares its thread with the coroutines beside it. */
class OthersTurnTests {
    private suspend fun withPair(block: suspend (client: TcpConnection, peer: TcpConnection) -> Unit) {
        val config =
            TransportConfig.Default
                .leaked()
                .withConnectTimeout(5.seconds)
                .withIo(IoTuning.Default.withReadBufferSize(1024.bytes))
        val server = PlatformTcpListener.allocate()
        val accepted = server.bindLoopback()
        val side = CompletableDeferred<TcpConnection>()
        val collection = CoroutineScope(Dispatchers.Default).launch { accepted.collect { side.complete(it.asTestConnection()) } }
        val client = TcpConnection.allocate(config)
        try {
            client.open(Dial("127.0.0.1", server.port()))
            block(client.asTestConnection(), side.await())
        } finally {
            client.close()
            if (side.isCompleted) side.await().closeInBackground()
            server.close()
            collection.cancel()
        }
    }

    /**
     * The sibling runs only when the reader gives its thread up, and cancels it there: what the reader had not taken yet is still in the
     * socket, in order. A turn given after the receive would lose the bytes it holds; with none, the reader takes everything first.
     */
    @Test
    fun aReaderCancelledWhereItGivesItsThreadUpHasTakenNothingItDoesNotReturn() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            // A read's room is asked for as 1 to 2 KiB and is 4 where the pool has nothing smaller: 256 reads at least.
            val total = 1024 * 1024
            withPair { client, peer ->
                val sending =
                    launch(Dispatchers.Default) {
                        val data = BufferFactory.Default.allocate(total.bytes)
                        for (i in 0 until total) data.writeByte((i % 251).toByte())
                        data.resetForRead()
                        peer.writeOrThrow(data, 30.seconds)
                        data.freeIfNeeded()
                    }
                var consumed = 0

                suspend fun readOnce() {
                    val got = client.readBuffer(30.seconds)
                    try {
                        while (got.remaining() > 0) {
                            check(got.readByte() == (consumed % 251).toByte()) { "byte $consumed" }
                            consumed++
                        }
                    } finally {
                        got.freeIfNeeded()
                    }
                }
                val oneThread = Dispatchers.Default.limitedParallelism(1)
                val reader = launch(oneThread) { while (consumed < total) readOnce() }
                launch(oneThread) {
                    while (consumed == 0) yield()
                    reader.cancelAndJoin()
                }.join()
                assertTrue(consumed in 1 until total, "the reader kept its thread: it took $consumed of $total first")
                while (consumed < total) readOnce()
                sending.join()
            }
        }

    /** One read of the socket brings many messages: the calls of the reader count, not the reads of the socket. */
    @Test
    fun aReaderOfMessagesThatOneReadBroughtGivesItsThreadUp() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val total = 1000
            withPair { client, peer ->
                val data = BufferFactory.Default.allocate(total.bytes)
                for (i in 0 until total) data.writeByte(1)
                data.resetForRead()
                peer.writeOrThrow(data, 30.seconds)
                data.freeIfNeeded()
                val longest = withContext(Dispatchers.Default.limitedParallelism(1)) { client.longestRowOfReads(total) }
                assertTrue(longest <= 64, "$longest reads in a row with no turn for the others")
            }
        }

    @Test
    fun aWriterThatAlwaysFindsRoomGivesItsThreadUp() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            withPair { client, peer ->
                val oneThread = Dispatchers.Default.limitedParallelism(1)
                val message = BufferFactory.Default.allocate(1.bytes)
                message.writeByte(7)
                var writes = 0
                val writer =
                    launch(oneThread, start = CoroutineStart.LAZY) {
                        // 1000 bytes: no socket is ever full of them, and nobody reads.
                        while (writes < WRITES) {
                            message.resetForRead()
                            client.writeOrThrow(message, 30.seconds)
                            writes++
                        }
                    }
                // Started from the thread it is to share, by the one who waits for it: it cannot be done before that one is in the queue.
                launch(oneThread) {
                    writer.start()
                    while (writes == 0) yield()
                    writer.cancelAndJoin()
                }.join()
                assertTrue(writes in 1 until WRITES, "the writer kept its thread for all of its $writes writes")
                message.freeIfNeeded()
                check(peer.life() == TcpConnectionLife.Open)
            }
        }

    private companion object {
        const val WRITES = 1000
    }
}
