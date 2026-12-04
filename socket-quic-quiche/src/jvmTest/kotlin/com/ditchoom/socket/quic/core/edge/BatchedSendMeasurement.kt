package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.socket.quic.FlowControl
import com.ditchoom.socket.quic.IdleTimeout
import com.ditchoom.socket.quic.NetShim
import com.ditchoom.socket.quic.NotNow
import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.QuicSendStream
import com.ditchoom.socket.quic.QuicStream
import com.ditchoom.socket.quic.StreamSend
import com.ditchoom.socket.quic.UdpBatching
import com.ditchoom.socket.quic.core.demux.loopbackV4
import com.ditchoom.socket.quic.core.loop.LoopSet
import com.ditchoom.socket.quic.core.ready.NetStack
import com.ditchoom.socket.quic.core.testing.testNetStack
import com.ditchoom.socket.quic.getOrElse
import com.ditchoom.socket.quic.readEach
import com.ditchoom.socket.testkit.flight.recordedBlocking
import jdk.jfr.Configuration
import jdk.jfr.Recording
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * MEASUREMENT, not a gate: bulk over loopback with the sender's datagrams batched into one kernel call per pass
 * ([UdpBatching.Newest]) against one datagram per call ([UdpBatching.OneDatagramPerCall]). The client's
 * batching: one client connection per mode, each on a loop of its own, one server. Every round runs each cell once, in alternating order; the first
 * `MEASURE_WARMUP` rounds are dropped. Per cell: MiB/s, process CPU ms per MiB (both ends share the process), the
 * sending loop thread's CPU ms per MiB, and datagrams per send call at the client's socket. Then one JFR method profile
 * per mode (upload) into build/batched-send/. Run with `MEASURE_BATCH=1` (`MEASURE_ROUNDS`, `MEASURE_WARMUP`, `MEASURE_MIB`, `MEASURE_PROFILED_ROUNDS`, `MEASURE_V6`).
 */
class BatchedSendMeasurement {
    private val loops = ArrayList<LoopSet>()

    @AfterTest
    fun closeLoops() = loops.forEach { it.close() }

    /** The client's kernel calls, counted: send calls and the datagrams they took. */
    private class Counting(
        private val real: NetShim,
    ) : NetShim by real {
        val calls = AtomicLong()
        val datagrams = AtomicLong()

        override fun udpSend(
            fd: Int,
            family: Int,
            mode: Int,
            base: Long,
            stride: Int,
            records: Long,
            count: Int,
            segments: Int,
        ): Long {
            val result = real.udpSend(fd, family, mode, base, stride, records, count, segments)
            calls.incrementAndGet()
            datagrams.addAndGet(result and 0xFFFF_FFFFL)
            return result
        }
    }

    private class Cell(
        val name: String,
        val run: suspend () -> Unit,
        val shim: Counting,
        val sender: () -> Long,
    ) {
        val mibPerSecond = ArrayList<Double>()
        val cpuPerMib = ArrayList<Double>()
        val loopCpuPerMib = ArrayList<Double>()
        val callerCpuPerMib = ArrayList<Double>()
        val datagramsPerCall = ArrayList<Double>()
    }

    @Test
    fun batchedAgainstOneDatagramPerCall() {
        if (System.getenv("MEASURE_BATCH") != "1") return
        val rounds = System.getenv("MEASURE_ROUNDS")?.toIntOrNull() ?: 9
        val warmUp = System.getenv("MEASURE_WARMUP")?.toIntOrNull() ?: 2
        val mib = System.getenv("MEASURE_MIB")?.toIntOrNull() ?: 64
        val values = mib * MIB / VALUE
        val modes = listOf(UdpBatching.Newest, UdpBatching.OneDatagramPerCall)
        val real = (testNetStack as NetStack.Native)
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
        val report = StringBuilder()

        fun say(line: String) {
            println(line)
            report.appendLine(line)
        }

        fun loopCpu(prefix: String): Long =
            Thread
                .getAllStackTraces()
                .keys
                .filter { it.name.startsWith(prefix) && !it.name.contains("handler") }
                .sumOf { threads.getThreadCpuTime(it.id) }
        recordedBlocking {
            val uploaded = Channel<Long>(Channel.UNLIMITED)
            val shims = modes.associateWith { Counting(real.shim) }
            val sets = modes.associateWith { LoopSet(1, stack = NetStack.Native(shims.getValue(it), real.waits)).also(loops::add) }
            // `MEASURE_V6=1` measures over ::1: on WSL2 127.0.0.1 is a virtual NIC, not the kernel's loopback.
            val v6 = System.getenv("MEASURE_V6") == "1"
            val bind = if (v6) PathKey(6, 0, 0L, 1L) else loopbackV4()
            withCoreServer(bind = bind, options = options, onConnection = { core ->
                core.public().handleStreams { incoming ->
                    val stream = incoming as QuicStream
                    var bytes = 0L
                    stream.receive.readEach { buffer ->
                        bytes += buffer.remaining()
                        buffer.position(buffer.limit())
                    }
                    uploaded.send(bytes)
                }
            }) { server ->
                val clients =
                    modes.associateWith {
                        connectCore(
                            server.port,
                            host = if (v6) "::1" else "127.0.0.1",
                            loops = sets.getValue(it),
                            options = options.copy(udpBatching = it),
                        ).connection.public()
                    }
                val cells =
                    modes.map { mode ->
                        Cell(
                            "upload, client $mode",
                            run = {
                                val (send, _) = clients.getValue(mode).openStream().getOrElse { fail("no stream: $it") }
                                sendAll(send, values)
                                send.finish()
                                val got = withTimeout(120.seconds) { uploaded.receive() }
                                if (got != values.toLong() * VALUE) fail("$mode: server read $got B of ${values.toLong() * VALUE}")
                            },
                            shim = shims.getValue(mode),
                            sender = { loopCpu(LoopSet.THREAD_PREFIX) },
                        )
                    }
                say(
                    "[batch] ${testNetStack.javaClass.simpleName} ${real.shim.binding} on ${System.getProperty(
                        "os.name",
                    )} ${System.getProperty(
                        "os.version",
                    )}, ${Runtime.getRuntime().availableProcessors()} cpus; $mib MiB per cell, $rounds rounds, first $warmUp dropped",
                )
                for (round in 0 until rounds) {
                    val order = if (round % 2 == 0) cells else cells.reversed()
                    for (cell in order) {
                        val calls0 = cell.shim.calls.get()
                        val datagrams0 = cell.shim.datagrams.get()
                        val cpu0 = os.processCpuTime
                        val loop0 = cell.sender()
                        val caller0 = threads.currentThreadCpuTime
                        val t0 = System.nanoTime()
                        cell.run()
                        val seconds = (System.nanoTime() - t0) / 1e9
                        if (round < warmUp) continue
                        cell.mibPerSecond += mib / seconds
                        cell.cpuPerMib += (os.processCpuTime - cpu0) / 1e6 / mib
                        cell.loopCpuPerMib += (cell.sender() - loop0) / 1e6 / mib
                        cell.callerCpuPerMib += (threads.currentThreadCpuTime - caller0) / 1e6 / mib
                        cell.datagramsPerCall += (cell.shim.datagrams.get() - datagrams0).toDouble() / (cell.shim.calls.get() - calls0)
                    }
                }
                for (cell in cells) {
                    say(
                        "[batch] %-36s MiB/s %s | process CPU ms/MiB %s | client loops CPU ms/MiB %s | caller CPU ms/MiB %s | datagrams per qnet send call %s"
                            .format(
                                cell.name,
                                spread(cell.mibPerSecond),
                                spread(cell.cpuPerMib),
                                spread(cell.loopCpuPerMib),
                                spread(cell.callerCpuPerMib),
                                spread(cell.datagramsPerCall),
                            ),
                    )
                }
                File("build/batched-send").mkdirs()
                for (cell in cells) {
                    val file = File("build/batched-send/${cell.name.replace(Regex("[^A-Za-z0-9]+"), "-")}.jfr")
                    Recording(Configuration.getConfiguration("profile")).use { recording ->
                        // Most of a loop's time is spent in native code (quiche, qnet): sample it finely.
                        recording.enable("jdk.NativeMethodSample").withPeriod(java.time.Duration.ofMillis(1))
                        recording.enable("jdk.ExecutionSample").withPeriod(java.time.Duration.ofMillis(1))
                        recording.start()
                        repeat(System.getenv("MEASURE_PROFILED_ROUNDS")?.toIntOrNull() ?: PROFILED_ROUNDS) { cell.run() }
                        recording.stop()
                        recording.dump(file.toPath())
                    }
                    say("[batch] profile of ${cell.name}: ${file.absolutePath}")
                }
                File("build/batched-send/report.txt").writeText(report.toString())
                clients.values.forEach { it.close() }
            }
        }
    }

    private suspend fun sendAll(
        send: QuicSendStream,
        count: Int,
    ) {
        var i = 0
        while (i < count) {
            when (val sent = send.trySend(PAYLOAD, Bytes)) {
                StreamSend.Sent -> i++
                is NotNow.WindowFull -> sent.awaitRoom()
                else -> fail("not sent: $sent")
            }
        }
    }

    /** The payload's bytes as they are: [VALUE] bytes. */
    private object Bytes : Encoder<ByteArray> {
        override fun encode(
            buffer: WriteBuffer,
            value: ByteArray,
            context: EncodeContext,
        ) = buffer.writeBytes(value).let { }

        override fun wireSize(
            value: ByteArray,
            context: EncodeContext,
        ): WireSize = WireSize.Exact(value.size)
    }

    private companion object {
        const val MIB = 1024 * 1024
        const val VALUE = 64 * 1024
        const val PROFILED_ROUNDS = 20
        val PAYLOAD = ByteArray(VALUE) { (it * 7 + 3).toByte() }

        val options =
            coreTestOptions.copy(
                idleTimeout = IdleTimeout.After(60.seconds),
                flowControl =
                    FlowControl(
                        initialMaxData = 64L * MIB,
                        initialMaxStreamDataBidiLocal = 16L * MIB,
                        initialMaxStreamDataBidiRemote = 16L * MIB,
                    ),
            )

        fun spread(of: List<Double>): String {
            val sorted = of.sorted()
            return "%.2f [%.2f-%.2f]".format(sorted[sorted.size / 2], sorted.first(), sorted.last())
        }
    }
}
