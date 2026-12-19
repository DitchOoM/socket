package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.testkit.wroteBytes
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.PlatformTcpListener
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * A [ReadBuffer] that is none of the platform's own buffer types, so a socket cannot reach native memory or a
 * backing array through it and must read it byte by byte. It forwards every read to [inner] and records each
 * position the socket sets, in [positionSets].
 */
private class ForeignReadBuffer(
    private val inner: ReadBuffer,
) : ReadBuffer by inner {
    val positionSets = mutableListOf<Int>()

    override fun position(newPosition: Int) {
        positionSets.add(newPosition)
        inner.position(newPosition)
    }
}

/**
 * Pins that `TcpConnection.write` accepts any [ReadBuffer]: the bytes of `[position, limit)` reach the peer exactly,
 * the position is set once, past them, and the limit and the bytes beyond it are never touched.
 */
class ForeignReadBufferWriteTests {
    @Test
    fun foreignBufferWindowArrivesByteExact() =
        runTestNoTimeSkipping {
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping
            val wanted = 40
            val server = PlatformTcpListener.allocate()
            val flow = server.bindLoopback()
            val received = CompletableDeferred<List<Byte>>()
            val serverJob =
                launch(Dispatchers.Default) {
                    flow.serveEach { peer ->
                        val got = ArrayList<Byte>()
                        while (got.size < wanted) {
                            val buf = peer.readBuffer(5.seconds)
                            if (buf.remaining() == 0) break
                            while (buf.hasRemaining()) got.add(buf.readByte())
                        }
                        received.complete(got)
                    }
                }
            val client = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            client.open(Dial("127.0.0.1", server.port()))

            // The window [7, 47) of 64 bytes; every byte outside it is a sentinel that must never reach the wire.
            val backing = BufferFactory.Default.allocate(64.bytes)
            repeat(64) { i -> backing.writeByte(if (i in 7 until 47) i.toByte() else 0x7F) }
            backing.position(7)
            backing.setLimit(47)
            val foreign = ForeignReadBuffer(backing)

            val written = client.writeAvailable(foreign, 5.seconds).wroteBytes()
            assertEquals(wanted, written)
            assertEquals(47, backing.position(), "position advances once, past the bytes written")
            assertEquals(47, backing.limit(), "the limit is never written")
            assertEquals(listOf(47), foreign.positionSets, "the position is set once, to its end, never moved and restored")

            val got = received.await()
            assertEquals((7 until 47).map { it.toByte() }, got)
            client.close()
            server.close()
            serverJob.cancel()
        }
}
