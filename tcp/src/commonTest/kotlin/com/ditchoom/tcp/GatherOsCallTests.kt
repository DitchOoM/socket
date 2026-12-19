@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.chunk.TallySnapshot
import com.ditchoom.io.chunk.WriteCounting
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.PlatformTcpListener
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * What S0's counters say about S1 on every TCP engine (owned loop, io_uring, Network.framework, Node): a header and a body written as one gather are ONE
 * operating-system operation naming two buffers (`writev` / `sendmsg` / one send / one corked flush), where the same two buffers written one after the other are two.
 */
class GatherOsCallTests {
    private fun buffer(size: Int) =
        BufferFactory.Default.allocate(size.bytes).also { b ->
            repeat(size) { b.writeByte(it.toByte()) }
            b.resetForRead()
        }

    /** What every engine counted so far, added: a test runs one engine's sockets. */
    private fun counted(): TallySnapshot {
        val all = WriteCounting.snapshots().values
        // An engine's tally exists from its first socket: none before the first one is made.
        return all.fold(TallySnapshot(0, 0, 0, 0, 0, 0, 0, 0)) { a, b ->
            TallySnapshot(
                a.writeCalls + b.writeCalls,
                a.buffersWritten + b.buffersWritten,
                a.osCalls + b.osCalls,
                a.osBuffers + b.osBuffers,
                a.osBytes + b.osBytes,
                a.bytesCopied + b.bytesCopied,
                a.gathersSplit + b.gathersSplit,
                a.shortWrites + b.shortWrites,
            )
        }
    }

    @Test
    fun aHeaderAndABodyAreOneOperationNotTwo() =
        runTestNoTimeSkipping {
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping
            WriteCounting.enable()
            try {
                val server = PlatformTcpListener.allocate()
                val flow = server.bindLoopback()
                val allRead = kotlinx.coroutines.CompletableDeferred<Unit>()
                val job =
                    kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
                        flow.serveEach { peer ->
                            var left = 2 * (64 + 1024)
                            while (left > 0) left -= peer.readBuffer(5.seconds).remaining()
                            allRead.complete(Unit)
                        }
                    }
                val client = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
                client.open(Dial("127.0.0.1", server.port()))
                val before = counted()

                client.writeGathered(listOf(buffer(64), buffer(1024)), 5.seconds)
                val afterGather = counted()
                assertEquals(1, afterGather.osCalls - before.osCalls, "one OS operation for the gather")
                assertEquals(2, afterGather.osBuffers - before.osBuffers, "naming both buffers")
                assertEquals(1, afterGather.writeCalls - before.writeCalls)
                assertEquals((64 + 1024).toLong(), afterGather.osBytes - before.osBytes)

                // The old behaviour, for the table: the same two buffers as two writes.
                val h = buffer(64)
                val b = buffer(1024)
                client.writeAvailable(h, 5.seconds)
                client.writeAvailable(b, 5.seconds)
                val afterSerial = counted()
                assertEquals(2, afterSerial.osCalls - afterGather.osCalls, "two OS operations for two writes")
                assertTrue(afterSerial.osBuffers - afterGather.osBuffers == 2L)
                val gatherCalls = afterGather.osCalls - before.osCalls
                val gatherBuffers = afterGather.osBuffers - before.osBuffers
                val serialCalls = afterSerial.osCalls - afterGather.osCalls
                val serialBuffers = afterSerial.osBuffers - afterGather.osBuffers
                println(
                    "GATHER-OS-CALLS gather: osCalls=$gatherCalls osBuffers=$gatherBuffers " +
                        "serial: osCalls=$serialCalls osBuffers=$serialBuffers",
                )
                // The handler has read what was written before the server is closed: closing it first ended the handler's read.
                kotlinx.coroutines.withTimeout(10.seconds) { allRead.await() }
                client.close()
                server.close()
                job.cancel()
            } finally {
                WriteCounting.disable()
            }
        }
}
