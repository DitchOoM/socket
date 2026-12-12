package com.ditchoom.tcp

import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.transport.ClientSocket
import com.ditchoom.transport.ServerSocket
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * What a reader was handed must not change afterwards. A `net.Socket` read normally delivers a `Buffer` that owns its
 * `ArrayBuffer`, but a `Buffer` that is a slice of Node's shared pool (a `unshift`ed or pushed chunk, `Buffer.from`)
 * also reaches the `data` listener, and so does a `Buffer` its producer reuses. The server's accepted socket must
 * isolate a pooled chunk exactly as the client's does.
 */
class NodeServerReadIsolationTests {
    private fun pooledChunk(text: String): dynamic = js("Buffer.from(text)")

    private fun emitData(
        socket: NodeSocket,
        chunk: dynamic,
    ) {
        socket.netSocket!!.asDynamic().emit("data", chunk)
    }

    @Test
    fun serverReaderBytesSurviveAPooledSourceBeingOverwritten() =
        runTestNoTimeSkipping {
            val server = ServerSocket.allocate()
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
            val client = ClientSocket.allocate(TransportConfig.Default)
            client.open(server.port(), "127.0.0.1")
            val serverSide = accepted.await()

            val chunk = pooledChunk("pooled-payload")
            assertTrue((chunk.buffer.byteLength as Int) > (chunk.byteLength as Int), "Buffer.from(small) is a pool slice")
            emitData(serverSide, chunk)
            // The pool's other tenants (or a producer reusing its buffer) overwrite the bytes after delivery.
            chunk.fill(0x21)
            val heard = serverSide.read(Deadline.Within(5.seconds)) { it.copy() }.fold({ it }, { error("read failed: $it") })
            assertEquals("pooled-payload", heard.readByteArray(heard.remaining()).decodeToString())

            release.complete(Unit)
            client.close()
            server.close()
            serverJob.cancel()
        }
}
