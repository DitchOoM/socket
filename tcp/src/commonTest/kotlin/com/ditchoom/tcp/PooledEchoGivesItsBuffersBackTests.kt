package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.io.testkit.wroteBytes
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * A plain echo over the operating system's TCP with pooled buffers, on every platform: what a write takes from a pooled buffer (a view, a
 * copy for the platform's send) is given back, so when the buffers are freed and the connections closed every pool buffer is back. One
 * run over a pool on native memory and one over a pool on heap memory: the platforms take different paths for them.
 */
class PooledEchoGivesItsBuffersBackTests {
    private fun held(pool: BufferPool): Long = pool.stats().let { it.poolMisses - it.currentPoolSize }

    private suspend fun echoOver(pool: BufferPool) =
        coroutineScope {
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@coroutineScope
            val config =
                TransportConfig.Default
                    .leaked()
                    .withBufferFactory(pool)
                    .withConnectTimeout(5.seconds)
            val server = PlatformTcpListener.allocate(config)
            val flow = server.bindLoopback()
            val served = CompletableDeferred<Unit>()
            val serverJob =
                launch(Dispatchers.Default) {
                    flow.serveEach { peer ->
                        var echoed = 0
                        while (echoed < SIZE) {
                            val buf = peer.readBuffer(5.seconds)
                            if (buf.remaining() == 0) break
                            echoed += buf.remaining()
                            peer.writeAvailable(buf, 5.seconds)
                            buf.freeNativeMemory()
                        }
                        served.complete(Unit)
                    }
                }
            val client = TcpConnection.allocate(config)
            client.open(Dial("127.0.0.1", server.port()))
            val out = pool.allocate(SIZE.bytes)
            repeat(SIZE) { out.writeByte(it.toByte()) }
            out.resetForRead()
            assertEquals(SIZE, client.writeAvailable(out, 5.seconds).wroteBytes())
            out.freeNativeMemory()
            var back = 0
            while (back < SIZE) {
                val buf = client.readBuffer(5.seconds)
                if (buf.remaining() == 0) break
                back += buf.remaining()
                buf.freeNativeMemory()
            }
            assertEquals(SIZE, back)
            served.await()
            client.close()
            server.close()
            serverJob.cancel()
            // The ends of the connections give back what they held on their own threads: the pool is full again when they have.
            withTimeoutOrNull(20.seconds) { while (held(pool) > 0) yield() }
            assertEquals(0L, held(pool), "buffers still out of the pool: ${pool.stats()}")
        }

    @Test
    fun anEchoOverAPoolOnNativeMemoryLeavesNoBufferOut() =
        runTestNoTimeSkipping {
            echoOver(BufferPool(threadingMode = ThreadingMode.MultiThreaded, defaultBufferSize = 4.KiB, factory = BufferFactory.Default))
        }

    @Test
    fun anEchoOverAPoolOnHeapMemoryLeavesNoBufferOut() =
        runTestNoTimeSkipping {
            echoOver(BufferPool(threadingMode = ThreadingMode.MultiThreaded, defaultBufferSize = 4.KiB, factory = BufferFactory.managed()))
        }

    private companion object {
        const val SIZE = 3000
    }
}
