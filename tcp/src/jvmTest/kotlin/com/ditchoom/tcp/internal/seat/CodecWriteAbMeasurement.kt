@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.io.chunk.WriteCounting
import com.ditchoom.io.flush
import com.ditchoom.io.queue
import com.ditchoom.io.write
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.asTestConnection
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.locks.LockSupport
import kotlin.test.Test

/**
 * Old against new, same connection shape: `old` encodes into a buffer the caller owns and sends it ([send], what a user does
 * today); `new` is `write(value, codec)` and one `flush` per burst. Opt-in: `SOCKET_AB_CODECWRITE=<out file> in the environment`. Interleaved
 * rounds, old and new swapping who goes first; a burst is waited out to the peer's last byte, and the first message's latency is
 * the peer's own clock at its first byte.
 *
 * Reads the writer thread's allocated bytes, so it is listed in gradle/allocation-gate-classes.txt.
 */
class CodecWriteAbMeasurement {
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

    @Volatile private var received = 0L

    @Volatile private var markBytes = Long.MAX_VALUE

    @Volatile private var markNanos = 0L

    private class Row(
        val mode: String,
        val size: Int,
        val burst: Int,
        val messagesPerSecond: Double,
        val osCallsPerBurst: Double,
        val cpuMicrosPerMessage: Double,
        val bytesPerMessage: Double,
        val firstP50Micros: Double,
        val firstP99Micros: Double,
    )

    @Test
    fun measure() {
        // Only the environment turns it on. A file in the home directory used to do it too, and a box that once held such a file ran this
        // measurement (548 s) inside every jvmTest. Name the class to measure: `--tests '*CodecWriteAbMeasurement' ` with the variable set.
        val out = System.getenv("SOCKET_AB_CODECWRITE") ?: return
        val rows = mutableListOf<Row>()
        runBlocking {
            WriteCounting.enable()
            ServerSocketChannel.open().use { server ->
                server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
                val channel = SocketChannel.open(server.localAddress)
                val link = SeatAcceptedTcpConnection(channel, TcpConfig.client(TransportConfig.Default))
                val peer = server.accept()
                val reader =
                    Thread {
                        val into = ByteBuffer.allocateDirect(1 shl 20)
                        while (true) {
                            into.clear()
                            val n = peer.read(into)
                            if (n < 0) return@Thread
                            received += n
                            if (markNanos == 0L && received >= markBytes) markNanos = System.nanoTime()
                        }
                    }.also {
                        it.isDaemon = true
                        it.start()
                    }
                try {
                    val cells = listOf(64 to 1, 64 to 100, 64 to 1000, 512 to 1, 512 to 100, 512 to 1000)
                    repeat(WARM_ROUNDS) { cells.forEach { (size, burst) -> cell(link.asTestConnection(), "new", size, burst, 0.2) } }
                    repeat(ROUNDS) { round ->
                        for ((size, burst) in cells) {
                            val order = if (round % 2 == 0) listOf("old", "new") else listOf("new", "old")
                            for (mode in order) rows.add(cell(link.asTestConnection(), mode, size, burst, 1.0))
                        }
                    }
                } finally {
                    link.close()
                    peer.close()
                    reader.join(1000)
                }
            }
        }
        val text =
            StringBuilder("size\tburst\tmode\tmsgs_per_s\tos_calls_per_burst\tcpu_us_per_msg\tB_per_msg\tfirst_p50_us\tfirst_p99_us\n")
        for (group in rows
            .groupBy {
                Triple(
                    it.size,
                    it.burst,
                    it.mode,
                )
            }.toSortedMap(compareBy({ it.first }, { it.second }, { it.third }))) {
            val g = group.value

            fun med(f: (Row) -> Double) = g.map(f).sorted()[g.size / 2]
            text.append(
                "${group.key.first}\t${group.key.second}\t${group.key.third}\t%.0f\t%.2f\t%.3f\t%.1f\t%.1f\t%.1f\n".format(
                    med { it.messagesPerSecond },
                    med { it.osCallsPerBurst },
                    med { it.cpuMicrosPerMessage },
                    med { it.bytesPerMessage },
                    med { it.firstP50Micros },
                    med { it.firstP99Micros },
                ),
            )
        }
        java.io.File(out).writeText(text.toString())
        print(text)
    }

    private suspend fun cell(
        link: com.ditchoom.tcp.TcpConnection,
        mode: String,
        size: Int,
        burst: Int,
        scale: Double,
    ): Row {
        val codec = Message(size)
        val bursts = (TARGET_MESSAGES * scale / burst).toInt().coerceAtLeast(20)
        val scratch = BufferFactory.Default.allocate(size.bytes)
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
        val id = Thread.currentThread().id
        val firsts = LongArray(bursts)

        fun osCalls() = WriteCounting.snapshots()["jvm-seat"]?.osCalls ?: 0L
        val callsBefore = osCalls()
        val allocBefore = threads.getThreadAllocatedBytes(id)
        val cpuBefore = os.processCpuTime
        val start = System.nanoTime()
        for (b in 0 until bursts) {
            val target = received + burst.toLong() * size
            markNanos = 0L
            markBytes = received + size
            val t0 = System.nanoTime()
            if (mode == "old") {
                for (i in 0 until burst) {
                    scratch.resetForWrite()
                    codec.encode(scratch, i, EncodeContext.Empty)
                    scratch.resetForRead()
                    link.write(scratch).fold({ }, { error("$it") })
                }
            } else {
                for (i in 0 until burst) link.queue(i, codec).fold({ }, { error("$it") })
                link.flush().fold({ }, { error("$it") })
            }
            var spins = 0
            while (received < target) {
                if (spins++ > 200) LockSupport.parkNanos(5_000) else Thread.onSpinWait()
            }
            val m = markNanos
            firsts[b] = if (m == 0L) System.nanoTime() - t0 else m - t0
        }
        val wall = (System.nanoTime() - start) / 1e9
        val messages = bursts.toLong() * burst
        val cpu = (os.processCpuTime - cpuBefore) / 1e3
        firsts.sort()
        return Row(
            mode,
            size,
            burst,
            messages / wall,
            (osCalls() - callsBefore).toDouble() / bursts,
            cpu / messages,
            (threads.getThreadAllocatedBytes(id) - allocBefore).toDouble() / messages,
            firsts[bursts / 2] / 1e3,
            firsts[(bursts * 99 / 100).coerceAtMost(bursts - 1)] / 1e3,
        )
    }

    private companion object {
        const val ROUNDS = 5
        const val WARM_ROUNDS = 2
        const val TARGET_MESSAGES = 200_000
    }
}
