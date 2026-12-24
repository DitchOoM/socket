package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.loop.DatagramClass
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.testkit.flight.recordedBlocking
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test

private val realClock = RealClock(RealTime.Measurement)

/**
 * MEASUREMENT, not a gate (`MEASURE_MEMORY=1`): the memory a loopback server and the process's shared client loops take
 * from their factories, counted at each allocation: the server's setup, the first connection (which starts the first
 * client loop), the second (the second loop) and each of the next 62 connections. Said on stdout as `[memory]` lines.
 */
class DatagramMemoryMeasurement {
    /** [real]'s memory, counting the bytes of every allocation. */
    private class Counting(
        private val real: BufferFactory = BufferPool.io,
    ) : BufferFactory by real {
        val bytes = AtomicLong()

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer = real.allocate(size, byteOrder).also { bytes.addAndGet(size.inWholeBytes) }
    }

    @Test
    fun memoryOfALoopbackServerAndItsClients() {
        if (System.getenv("MEASURE_MEMORY") != "1") return
        val server = Counting()
        val clients = Counting()
        recordedBlocking {
            withCoreEchoServer(realClock, factory = server) { served ->
                val setup = server.bytes.get()
                val opened = ArrayList<CoreClient>()

                fun kib(bytes: Long) = "%.1f KiB".format(bytes / 1024.0)
                try {
                    opened += connectCore(realClock, served.port, factory = clients, loops = realClock.loops)
                    val first = clients.bytes.get()
                    opened += connectCore(realClock, served.port, factory = clients, loops = realClock.loops)
                    val second = clients.bytes.get()
                    repeat(62) { opened += connectCore(realClock, served.port, factory = clients, loops = realClock.loops) }
                    val all = clients.bytes.get()
                    val perConnection = (all - second) / 62
                    println("[memory] server setup ${kib(setup)}; server after 64 connections ${kib(server.bytes.get())}")
                    println("[memory] client: 1st connection ${kib(first)}, 2nd ${kib(second - first)}, next 62 ${kib(perConnection)} each")
                    println("[memory] client loop ≈ ${kib(first - perConnection)} (1st connection less a connection's own)")
                } finally {
                    opened.forEach { it.connection.close(QuicError.NoError) }
                }
            }
        }
    }

    /** A client loop of each class, the first connection on it included: Standard's is a 1500-byte route's. */
    @Test
    fun memoryOfAClientLoopOfEachClass() {
        if (System.getenv("MEASURE_MEMORY") != "1") return
        recordedBlocking {
            withCoreEchoServer(realClock) { served ->
                for (datagrams in DatagramClass.entries) {
                    val clients = Counting()
                    val loops = LoopSet(1, clock = realClock, stack = testNetStack, datagrams = datagrams)
                    try {
                        val client = connectCore(realClock, served.port, loops = loops, factory = clients)
                        val kib = clients.bytes.get() / 1024.0
                        println("[memory] ${datagrams.name} client loop + its 1st connection: %.1f KiB".format(kib))
                        client.connection.close(QuicError.NoError)
                    } finally {
                        loops.close()
                    }
                }
            }
        }
    }
}
