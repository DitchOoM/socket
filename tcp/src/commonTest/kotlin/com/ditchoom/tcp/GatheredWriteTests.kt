package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.PlatformTcpListener
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * `writeGathered` writes every buffer whole, in order, as one gather: what the peer reads is the buffers' bytes back to
 * back, whether the send buffer takes them at once or only in pieces (a peer that reads late forces short writes at
 * arbitrary offsets, inside a buffer and across the boundary between two), and two gathers written at the same time
 * never interleave. Each buffer ends at its limit when the write is over.
 */
class GatheredWriteTests {
    private fun filled(
        size: Int,
        seed: Int,
    ): ReadBuffer =
        BufferFactory.Default.allocate(size.bytes).also { b ->
            for (i in 0 until size) b.writeByte(((i * 31 + seed) and 0xFF).toByte())
            b.resetForRead()
        }

    private fun expected(
        size: Int,
        seed: Int,
    ) = ByteArray(size) { ((it * 31 + seed) and 0xFF).toByte() }

    /** Serves one connection that waits [lateRead] before it reads, then reads until [total] bytes arrived. */
    private suspend fun gatheredOver(
        sizes: List<Int>,
        lateRead: kotlin.time.Duration,
    ) {
        if (!networkCapabilities().transports.contains(TransportKind.TCP)) return
        val total = sizes.sum()
        val server = PlatformTcpListener.allocate()
        val flow = server.bindLoopback()
        val received = kotlinx.coroutines.CompletableDeferred<ByteArray>()
        val serverJob =
            kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
                flow.serveEach { peer ->
                    delay(lateRead)
                    val got = ByteArray(total)
                    var at = 0
                    while (at < total) {
                        val buf = peer.readBuffer(10.seconds)
                        val n = buf.remaining()
                        for (i in 0 until n) got[at + i] = buf.readByte()
                        at += n
                    }
                    received.complete(got)
                }
            }
        val client = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
        client.open(Dial("127.0.0.1", server.port()))
        val buffers = sizes.mapIndexed { i, size -> filled(size, i) }
        val wrote = client.writeGathered(buffers, 30.seconds).fold({ it.count }, { error("gathered write failed: $it") })
        assertEquals(total, wrote)
        for (b in buffers) assertEquals(0, b.remaining(), "every buffer is written whole")
        val want = ByteArray(total)
        var at = 0
        sizes.forEachIndexed { i, size ->
            expected(size, i).copyInto(want, at)
            at += size
        }
        assertTrue(want.contentEquals(received.await()), "the peer reads the buffers back to back, in order")
        client.close()
        server.close()
        serverJob.cancel()
    }

    @Test
    fun aHeaderAndASmallBodyArriveBackToBack() = runTestNoTimeSkipping { gatheredOver(listOf(64, 1024), 0.milliseconds) }

    @Test
    fun aHeaderAndABodyOf64KiBArriveBackToBack() = runTestNoTimeSkipping { gatheredOver(listOf(64, 64 * 1024), 0.milliseconds) }

    @Test
    fun threeBuffersWithAnEmptyOneBetweenArriveBackToBack() =
        runTestNoTimeSkipping { gatheredOver(listOf(9, 0, 16 * 1024, 1), 0.milliseconds) }

    @Test
    fun aGatherLargerThanTheSendBufferResumesAcrossBufferBoundaries() =
        runTestNoTimeSkipping {
            gatheredOver(listOf(100, 3 * 1024 * 1024, 7, 2 * 1024 * 1024 + 13), 300.milliseconds)
        }

    @Test
    fun gathersWrittenAtTheSameTimeNeverInterleave() =
        runTestNoTimeSkipping {
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping
            val writers = 6
            val body = 200 * 1024
            val total = writers * (4 + body)
            val server = PlatformTcpListener.allocate()
            val flow = server.bindLoopback()
            val received = kotlinx.coroutines.CompletableDeferred<ByteArray>()
            val serverJob =
                kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
                    flow.serveEach { peer ->
                        delay(100.milliseconds)
                        val got = ByteArray(total)
                        var at = 0
                        while (at < total) {
                            val buf = peer.readBuffer(10.seconds)
                            val n = buf.remaining()
                            for (i in 0 until n) got[at + i] = buf.readByte()
                            at += n
                        }
                        received.complete(got)
                    }
                }
            val client = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            client.open(Dial("127.0.0.1", server.port()))
            (0 until writers)
                .map { w ->
                    async(Dispatchers.Default) {
                        val header =
                            BufferFactory.Default.allocate(4.bytes).also {
                                it.writeInt(w)
                                it.resetForRead()
                            }
                        val payload =
                            BufferFactory.Default.allocate(body.bytes).also { b ->
                                repeat(body) { b.writeByte(w.toByte()) }
                                b.resetForRead()
                            }
                        client.writeGathered(listOf(header, payload), 30.seconds).fold({ it }, { error("gathered write failed: $it") })
                    }
                }.awaitAll()
            val got = received.await()
            // Each gather is a 4-byte id then that many bytes of the id: whole, and each id once.
            var at = 0
            val seen = mutableSetOf<Int>()
            while (at < total) {
                val id = (0 until 4).fold(0) { acc, k -> (acc shl 8) or (got[at + k].toInt() and 0xFF) }
                assertTrue(seen.add(id), "gather $id arrived twice")
                for (i in 0 until body) assertEquals(id.toByte(), got[at + 4 + i], "gather $id interleaved at $i")
                at += 4 + body
            }
            assertEquals(writers, seen.size)
            client.close()
            server.close()
            serverJob.cancel()
        }
}
