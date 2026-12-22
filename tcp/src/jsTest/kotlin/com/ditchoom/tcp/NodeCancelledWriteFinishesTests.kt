@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.harness.NonDrainingPeer
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.isNodeJs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import org.khronos.webgl.Uint8Array
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The message rule on a Node write: once a write has started it finishes after a cancel, so the peer never sees half a message,
 * and the connection stays up. The caller leaves at once even though the peer reads nothing, gets its memory back and reuses it,
 * and the message still arrives whole, byte for byte what it wrote, ahead of the next one.
 *
 * Order is forced, not timed: the write runs to the point Node parked it (a write calls `socket.write` before it first suspends,
 * and the peer has not read), the test lets that happen with one `yield`, cancels, and only then lets the peer read.
 */
class NodeCancelledWriteFinishesTests {
    private val original: Byte = 0xAA.toByte()
    private val overwritten: Byte = 0xBB.toByte()
    private val marker: Byte = 0x11

    @Test
    fun aCancelledWriteFinishesWholeAndTheConnectionStaysUp() =
        runTestNoTimeSkipping {
            if (!isNodeJs) {
                println("[NodeCancelledWriteFinishesTests] SKIP: a browser has no TCP socket to write to")
                return@runTestNoTimeSkipping
            }
            val peerSocket = CompletableDeferred<Socket>()
            val portReady = CompletableDeferred<Int>()
            val server =
                nodeNet().createServer { socket ->
                    socket.on("error") { _ -> }
                    peerSocket.complete(socket) // paused: no 'data' listener yet, so it does not drain
                }
            server.listen(port = 0, host = "127.0.0.1") { portReady.complete(server.address()!!.port) }
            val port = portReady.await()
            val client =
                TcpConnection
                    .connect(
                        Dial("localhost", port),
                        TcpConfig.client(
                            TransportConfig.Default
                                .leaked()
                                .withWritePolicy(Deadline.UntilClosed)
                                .withConnectTimeout(5.seconds),
                            options = TcpOptions.Default.withSendBuffer(NonDrainingPeer.SMALL_SOCKET_BUFFER.bytes),
                        ),
                    ).orReturn { error("no connection: $it") }
            try {
                val size = 8 * 1024 * 1024 // far more than the loopback socket buffers can absorb
                val buffer = BufferFactory.Default.allocate(size.bytes)
                repeat(size) { buffer.writeByte(original) }
                buffer.resetForRead()

                val writer = launch { client.writeAvailable(buffer, Duration.INFINITE) }
                yield() // the write ran as far as Node parking its tail
                assertTrue(writer.isActive, "the write must still be parked on back-pressure when it is cancelled")
                writer.cancel()
                writer.join() // returns although the peer has read nothing

                buffer.resetForWrite()
                repeat(size) { buffer.writeByte(overwritten) }

                var received = 0
                var foreign = 0
                var tailMarkers = 0
                val everything = CompletableDeferred<Unit>()
                val peer = peerSocket.await()
                peer.on("data") { chunk ->
                    val bytes = chunk.unsafeCast<Uint8Array>()
                    for (i in 0 until bytes.length) {
                        val b = bytes.asDynamic()[i].unsafeCast<Int>().toByte()
                        if (received + i < size) {
                            if (b != original) foreign++
                        } else if (b == marker) {
                            tailMarkers++
                        }
                    }
                    received += bytes.length
                    if (received >= size + 1) everything.complete(Unit)
                }
                // A closed link ends the wait too: the assertions below then name what went missing.
                peer.on("end") { _ -> everything.complete(Unit) }
                peer.on("close") { _ -> everything.complete(Unit) }
                peer.resume()
                val next = launch { client.writeAvailable(oneByte(), Duration.INFINITE) }
                everything.await()
                next.join()

                assertEquals(0, foreign, "the peer received $foreign byte(s) the caller wrote after it cancelled")
                assertEquals(size + 1, received, "the message did not finish whole, or the link did not stay up for the next write")
                assertEquals(1, tailMarkers, "the next message did not follow the whole one")
            } finally {
                client.close()
                server.close {}
            }
        }

    private fun oneByte() =
        BufferFactory.Default.allocate(1.bytes).also {
            it.writeByte(marker)
            it.resetForRead()
        }
}
