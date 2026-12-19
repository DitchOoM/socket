@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.io.chunk.EarlyRuns
import com.ditchoom.io.chunk.SendBudget
import com.ditchoom.io.chunk.TallySnapshot
import com.ditchoom.io.chunk.WriteCounting
import com.ditchoom.io.flush
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * `write(value, codec)` over a real loopback connection on every TCP engine (owned loop, io_uring, Network.framework, Node):
 * a burst that fills several runs of the link's memory leaves in ONE operating-system call naming every run, and every byte
 * arrives in order; a close in the same turn as the writes loses none.
 */
class CodecWriteGatherTests {
    private class Message(
        val size: Int,
    ) : Codec<Int> {
        override val wireSize: WireSize = WireSize.exact(size.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ) {
            buffer.writeInt(value)
            repeat(size - 4) { buffer.writeByte(value.toByte()) }
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int = buffer.readInt().also { buffer.position(buffer.position() + size - 4) }
    }

    private fun counted(): TallySnapshot {
        val all = WriteCounting.snapshots().values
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

    /** Reads [count] messages of [size] bytes in order from the peer: each one's index is checked where it starts. */
    private suspend fun TcpConnection.expect(
        count: Int,
        size: Int,
    ) {
        var position = 0L // bytes read so far
        val total = count.toLong() * size
        while (position < total) {
            val bytes = readBuffer(10.seconds)
            while (bytes.hasRemaining()) {
                val offset = (position % size).toInt()
                if (offset == 0 && bytes.remaining() >= 4) {
                    assertEquals((position / size).toInt(), bytes.readInt(), "message ${position / size} out of order")
                    position += 4
                } else {
                    val step = minOf(bytes.remaining(), size - offset)
                    bytes.position(bytes.position() + step)
                    position += step
                }
            }
        }
        assertEquals(total, position)
    }

    /** 1000 x 64 B over four runs from one turn; returns (operating-system calls, buffers named) the burst took, a round at a time. */
    private fun burstCosts(early: EarlyRuns): List<Pair<Long, Long>> {
        val costs = mutableListOf<Pair<Long, Long>>()
        runTestNoTimeSkipping {
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping
            WriteCounting.enable()
            val server = PlatformTcpListener.allocate()
            val flow = server.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val accepted = CompletableDeferred<TcpConnection>()
            val scope = CoroutineScope(Dispatchers.Default)
            val job = scope.launch { flow.collect { accepted.complete(it) } }
            val config =
                TcpConfig.client(
                    TransportConfig.Default
                        .leaked()
                        .withConnectTimeout(5.seconds)
                        .withSendBudget(SendBudget(highBytes = 256 * 1024, lowBytes = 64 * 1024, early = early)),
                    options = TcpOptions.Default.withNoDelay(),
                )
            val client = TcpConnection.allocate(config)
            client.open(Dial("127.0.0.1", server.port()))
            val peer = accepted.await()
            try {
                val codec = Message(64)
                val turn = Dispatchers.Default.limitedParallelism(1)
                repeat(3) { round ->
                    val before = counted()
                    withContext(turn) {
                        for (i in 0 until 1000) client.write(i, codec).fold({ }, { error("$it") })
                        client.flush().fold({ }, { error("$it") })
                    }
                    peer.expect(1000, 64)
                    val after = counted()
                    assertEquals(4, after.osBuffers - before.osBuffers, "round $round: naming all four runs")
                    assertEquals(64_000L, after.osBytes - before.osBytes)
                    costs.add((after.osCalls - before.osCalls) to (after.osBuffers - before.osBuffers))
                }
            } finally {
                client.close()
                peer.close()
                server.close()
                job.cancel()
                WriteCounting.disable()
            }
        }
        return costs
    }

    @Test
    fun aBurstOverSeveralRunsIsOneOperationNamingEveryRun() {
        burstCosts(EarlyRuns.Never).forEachIndexed { round, (calls, _) ->
            assertEquals(1L, calls, "round $round: 1000 messages over four runs are one operation")
        }
    }

    /**
     * The first run leaves as it fills so the first message is not held for the burst, and the other three are one gather: at most
     * two operations (one when the connection was still writing the first and took the rest with it).
     */
    @Test
    fun aBurstWithTheFirstRunLeavingEarlyIsAtMostTwoOperations() {
        burstCosts(EarlyRuns.FirstRun).forEachIndexed { round, (calls, _) ->
            assertTrue(calls in 1L..2L, "round $round: the first run, then the other three in one gather, got $calls operations")
        }
    }

    @Test
    fun aCloseInTheTurnOfTheWritesLosesNoByte() =
        runTestNoTimeSkipping {
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping
            val server = PlatformTcpListener.allocate()
            val flow = server.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val accepted = CompletableDeferred<TcpConnection>()
            val scope = CoroutineScope(Dispatchers.Default)
            val job = scope.launch { flow.collect { accepted.complete(it) } }
            val client =
                TcpConnection.allocate(
                    TcpConfig.client(
                        TransportConfig.Default
                            .leaked()
                            .withConnectTimeout(5.seconds),
                        options = TcpOptions.Default.withNoDelay(),
                    ),
                )
            client.open(Dial("127.0.0.1", server.port()))
            val peer = accepted.await()
            try {
                val codec = Message(64)
                withContext(Dispatchers.Default.limitedParallelism(1)) {
                    for (i in 0 until 1000) client.write(i, codec).fold({ }, { error("$it") })
                    client.close() // no flush: close returns at once and what was written leaves first
                }
                peer.expect(1000, 64)
            } finally {
                client.close()
                peer.close()
                server.close()
                job.cancel()
            }
        }
}
