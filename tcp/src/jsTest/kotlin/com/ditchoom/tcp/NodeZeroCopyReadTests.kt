@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The read contract: a chunk a `data` listener receives is handed over, zero-copy. What the reader sees is exactly
 * the chunk's `[byteOffset, byteOffset + length)` of its `ArrayBuffer` (never the whole pool slab), and it aliases
 * the chunk's memory: a producer that writes the chunk after pushing it (which Node's stream contract forbids) is
 * visible to the reader, which proves nothing was copied.
 */
class NodeZeroCopyReadTests {
    /** 10 bytes at offset 40 of a 256-byte slab whose other bytes are 0x55. */
    private fun slabChunk(): dynamic = js("(function() { var big = Buffer.alloc(256, 0x55); return big.subarray(40, 50); })")()

    private fun emitData(
        socket: NodeSocket,
        chunk: dynamic,
    ) {
        socket.netSocket!!.asDynamic().emit("data", chunk)
    }

    private suspend fun assertDeliveredZeroCopy(
        socket: NodeSocket,
        chunk: dynamic,
    ) {
        assertEquals(40, chunk.byteOffset as Int)
        emitData(socket, chunk)
        chunk.fill(0x21) // after delivery: zero-copy means the reader sees this
        // copied only now, after the producer's write: it holds what the delivered view shows
        val heard = socket.read(Deadline.Within(5.seconds)) { copy() }.fold({ it }, { error("read failed: $it") })
        // exactly 10 bytes: a wrap of the whole slab from 0 would have 256, from the offset to the end 216
        assertEquals(10, heard.remaining())
        val bytes = heard.readByteArray(10)
        assertTrue(bytes.all { it == 0x21.toByte() }, "bytes must alias the chunk: ${bytes.toList()}")
    }

    @Test
    fun serverReadIsTheChunkRangeAndAliasesIt() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val server = PlatformTcpListener.allocate()
            val flow = server.bindLoopback()
            val accepted = CompletableDeferred<NodeSocket>()
            val release = CompletableDeferred<Unit>()
            val serverJob =
                launch(Dispatchers.Default) {
                    flow.collect { client ->
                        accepted.complete(client as NodeSocket)
                        release.await()
                    }
                }
            val client = TcpConnection.allocate(TransportConfig.Default.leaked())
            client.open(Dial("127.0.0.1", server.port()))
            assertDeliveredZeroCopy(accepted.await(), slabChunk())
            release.complete(Unit)
            client.close()
            server.close()
            serverJob.cancel()
        }

    @Test
    fun clientReadIsTheChunkRangeAndAliasesIt() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val server = PlatformTcpListener.allocate()
            val flow = server.bindLoopback()
            val release = CompletableDeferred<Unit>()
            val serverJob =
                launch(Dispatchers.Default) {
                    flow.collect { release.await() }
                }
            val client = TcpConnection.allocate(TransportConfig.Default.leaked())
            client.open(Dial("127.0.0.1", server.port()))
            assertDeliveredZeroCopy(client as NodeSocket, slabChunk())
            release.complete(Unit)
            client.close()
            server.close()
            serverJob.cancel()
        }
}
