@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.testkit.wroteBytes
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.isNodeJs
import kotlinx.coroutines.CompletableDeferred
import org.khronos.webgl.Uint8Array
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * A write of a buffer that is not a `JsBuffer` stages its bytes read by index: the source's position is written once, past
 * the bytes sent, and its limit never; the peer receives exactly the window between them.
 */
class NodeWriteLeavesTheSourceTests {
    @Test
    fun aWrappedBufferIsStagedWithoutMovingItAndArrivesWhole() =
        runTestNoTimeSkipping {
            if (!isNodeJs) {
                println("[NodeWriteLeavesTheSourceTests] SKIP: a browser has no TCP socket to write to")
                return@runTestNoTimeSkipping
            }
            val received = ArrayList<Byte>()
            val arrived = CompletableDeferred<Unit>()
            val portReady = CompletableDeferred<Int>()
            val server =
                Net.createServer { socket ->
                    socket.on("error") { _ -> }
                    socket.on("data") { chunk ->
                        val bytes = chunk.unsafeCast<Uint8Array>()
                        for (i in 0 until bytes.length) received += bytes.asDynamic()[i].unsafeCast<Int>().toByte()
                        if (received.size >= WINDOW) arrived.complete(Unit)
                    }
                }
            server.listen(port = 0, host = "127.0.0.1") { portReady.complete(server.address()!!.port) }
            val client =
                TcpConnection
                    .connect(
                        Dial("localhost", portReady.await()),
                        TransportConfig.Default.leaked().withConnectTimeout(5.seconds),
                    ).orReturn {
                        error("no connection: $it")
                    }
            try {
                val backing = BufferFactory.Default.allocate(SIZE.bytes)
                repeat(SIZE) { backing.writeByte(it.toByte()) }
                backing.position(START)
                backing.setLimit(START + WINDOW)
                val source = Watched(backing)

                assertEquals(WINDOW, client.writeAvailable(source, 5.seconds).wroteBytes())
                arrived.await()

                assertEquals(List(WINDOW) { (START + it).toByte() }, received.take(WINDOW))
                assertEquals(listOf(START + WINDOW), source.positions, "the position is written once, past the bytes sent")
                assertEquals(0, source.limitWrites, "the limit is never written")
            } finally {
                client.close()
                server.close {}
            }
        }

    /** Not a `JsBuffer`: records every position and limit written. */
    private class Watched(
        private val inner: PlatformBuffer,
    ) : ReadBuffer by inner {
        val positions = ArrayList<Int>()
        var limitWrites = 0

        override fun position(newPosition: Int) {
            positions += newPosition
            inner.position(newPosition)
        }

        override fun setLimit(limit: Int) {
            limitWrites++
            inner.setLimit(limit)
        }
    }

    private companion object {
        const val SIZE = 64
        const val START = 7
        const val WINDOW = 40
    }
}
