package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.PlatformBuffer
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
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * A plain echo over the operating system's TCP with pooled buffers, on every platform: what a write takes from a pooled buffer (a view, a
 * copy for the platform's send) is given back, so when the buffers are freed and the connections closed every pool buffer is back. One
 * run over a pool on native memory and one over a pool on heap memory: the platforms take different paths for them.
 */
@OptIn(ExperimentalAtomicApi::class, com.ditchoom.buffer.InternalBufferApi::class)
class PooledEchoGivesItsBuffersBackTests {
    /** A factory that counts what it made and what was freed, under a pool: the pool frees idle buffers too (a trim), so its own counters do not say what is out. */
    private class Counting(
        private val inner: BufferFactory,
    ) : BufferFactory {
        private val made = AtomicInt(0)
        private val freed = AtomicInt(0)

        val outstanding: Int get() = made.load() - freed.load()

        override val allocatesNativeMemory: Boolean get() = inner.allocatesNativeMemory

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            made.fetchAndIncrement()
            val buffer = inner.allocate(size, byteOrder)
            return object : PlatformBuffer by buffer, BufferWrapper {
                private val gone = AtomicInt(0)

                override fun wrapped(): PlatformBuffer = buffer

                override fun freeNativeMemory() {
                    if (gone.fetchAndIncrement() > 0) return
                    freed.fetchAndIncrement()
                    buffer.freeNativeMemory()
                }
            }
        }

        override fun wrap(
            array: ByteArray,
            byteOrder: ByteOrder,
        ): PlatformBuffer = inner.wrap(array, byteOrder)
    }

    /** What the factory under [pool] made and has not got back, less what lies idle in the pool. */
    private fun held(
        counting: Counting,
        pool: BufferPool,
    ): Long = counting.outstanding.toLong() - pool.stats().currentPoolSize

    private suspend fun echoOver(memory: BufferFactory) =
        coroutineScope {
            val counting = Counting(memory)
            val pool = BufferPool(threadingMode = ThreadingMode.MultiThreaded, defaultBufferSize = 4.KiB, factory = counting)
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
            withTimeoutOrNull(20.seconds) { while (held(counting, pool) > 0) yield() }
            assertEquals(0L, held(counting, pool), "buffers still out of the pool: ${pool.stats()}")
        }

    @Test
    fun anEchoOverAPoolOnNativeMemoryLeavesNoBufferOut() =
        runTestNoTimeSkipping {
            echoOver(BufferFactory.Default)
        }

    @Test
    fun anEchoOverAPoolOnHeapMemoryLeavesNoBufferOut() =
        runTestNoTimeSkipping {
            echoOver(BufferFactory.managed())
        }

    private companion object {
        const val SIZE = 3000
    }
}
