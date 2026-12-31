package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.StreamSend
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.demux.loopbackV4
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.readEach
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.testkit.flight.recordedBlocking
import jdk.jfr.Configuration
import jdk.jfr.Recording
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import java.io.File
import java.lang.management.ManagementFactory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.Measurement)

/**
 * MEASUREMENT, not a gate: bulk over loopback with the sender's datagrams batched into one kernel call per pass
 * ([UdpBatching.Newest]) against one datagram per call ([UdpBatching.OneDatagramPerCall]), in either direction: an
 * upload is sent by a client, a download by a server, and the receiving end always batches. One client loop and one
 * server per sending mode, all in this process. Every round runs each cell once, in alternating order; the first
 * `MEASURE_WARMUP` rounds are dropped. Per cell: MiB/s, process CPU ms per MiB (both ends share the process), the
 * sending loops' CPU ms per MiB, and datagrams per send call at the sender's socket. Then one JFR method profile per
 * cell into build/batched-send/. Run with `MEASURE_BATCH=1` (`MEASURE_DIRECTION=upload|download|both`,
 * `MEASURE_ROUNDS`, `MEASURE_WARMUP`, `MEASURE_MIB`, `MEASURE_PROFILED_ROUNDS`, `MEASURE_V6`).
 */
class BatchedSendMeasurement {
    private val loops = ArrayList<LoopSet>()

    @AfterTest
    fun closeLoops() = loops.forEach { it.close() }

    /** Which end sends the bulk. */
    private enum class Direction(
        val senderThreads: String,
    ) {
        Upload(LoopSet.THREAD_PREFIX),
        Download(SERVER_THREAD),
    }

    private class Cell(
        val name: String,
        val run: suspend () -> Unit,
        val shim: CountingShim,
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
        val directions =
            when (val asked = System.getenv("MEASURE_DIRECTION") ?: "upload") {
                "upload" -> listOf(Direction.Upload)
                "download" -> listOf(Direction.Download)
                "both" -> Direction.entries
                else -> fail("MEASURE_DIRECTION is upload, download or both, not $asked")
            }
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
            val clientShims = modes.associateWith { CountingShim(real.shim) }
            val serverShims = modes.associateWith { CountingShim(real.shim) }
            val sets =
                modes.associateWith {
                    LoopSet(1, clock = realClock, stack = NetStack.Native(clientShims.getValue(it), real.waits)).also(loops::add)
                }
            // `MEASURE_V6=1` measures over ::1: on WSL2 127.0.0.1 is a virtual NIC, not the kernel's loopback.
            val v6 = System.getenv("MEASURE_V6") == "1"
            val bind = if (v6) PeerKey.v6(0, 0L, 1L) else loopbackV4()
            val host = if (v6) "::1" else "127.0.0.1"

            // A stream of one byte asks for a download; any other is an upload, drained and counted.
            suspend fun serve(incoming: QuicIncomingStream) {
                val (send, receive) = incoming as QuicStream
                var bytes = 0L
                receive.seam.readEach { buffer ->
                    bytes += buffer.remaining()
                    buffer.position(buffer.limit())
                }
                if (bytes == 1L) sendAll(send, values) else uploaded.send(bytes)
                send.closeWrite()
            }
            withCoreServer(
                realClock,
                bind = bind,
                options = options.forServer(),
                stack = NetStack.Native(serverShims.getValue(UdpBatching.Newest), real.waits),
                onConnection = { core -> core.public().acceptEachStream { serve(this) } },
            ) { batchedServer ->
                withCoreServer(
                    realClock,
                    bind = bind,
                    options = options.withUdpBatching(UdpBatching.OneDatagramPerCall).forServer(),
                    stack = NetStack.Native(serverShims.getValue(UdpBatching.OneDatagramPerCall), real.waits),
                    onConnection = { core -> core.public().acceptEachStream { serve(this) } },
                ) { unbatchedServer ->
                    val ports = mapOf(UdpBatching.Newest to batchedServer.port, UdpBatching.OneDatagramPerCall to unbatchedServer.port)
                    // Keyed by (client mode, server mode); the receiving end always batches.
                    val clients = HashMap<Pair<UdpBatching, UdpBatching>, QuicConnection>()

                    suspend fun client(
                        clientMode: UdpBatching,
                        serverMode: UdpBatching,
                    ): QuicConnection =
                        clients.getOrPut(clientMode to serverMode) {
                            connectCore(
                                realClock,
                                ports.getValue(serverMode),
                                host = host,
                                loops = sets.getValue(clientMode),
                                options = options.withUdpBatching(clientMode),
                            ).connection.public()
                        }
                    val cells =
                        directions.flatMap { direction ->
                            modes.map { mode ->
                                when (direction) {
                                    Direction.Upload -> {
                                        val connection = client(mode, UdpBatching.Newest)
                                        Cell(
                                            "upload, client $mode",
                                            run = {
                                                val (send, _) = connection.open().getOrElse { fail("no stream: $it") }
                                                sendAll(send, values)
                                                send.closeWrite()
                                                val got = withTimeout(120.seconds) { uploaded.receive() }
                                                if (got !=
                                                    values.toLong() * VALUE
                                                ) {
                                                    fail("$mode: server read $got B of ${values.toLong() * VALUE}")
                                                }
                                            },
                                            shim = clientShims.getValue(mode),
                                            sender = { loopCpu(direction.senderThreads) },
                                        )
                                    }
                                    Direction.Download -> {
                                        val connection = client(UdpBatching.Newest, mode)
                                        Cell(
                                            "download, server $mode",
                                            run = {
                                                val (send, receive) = connection.open().getOrElse { fail("no stream: $it") }
                                                send.seam.tryWriteValue(REQUEST, Bytes)
                                                send.closeWrite()
                                                var got = 0L
                                                withTimeout(120.seconds) {
                                                    receive.seam.readEach { buffer ->
                                                        got += buffer.remaining()
                                                        buffer.position(buffer.limit())
                                                    }
                                                }
                                                if (got !=
                                                    values.toLong() * VALUE
                                                ) {
                                                    fail("$mode: client read $got B of ${values.toLong() * VALUE}")
                                                }
                                            },
                                            shim = serverShims.getValue(mode),
                                            sender = { loopCpu(direction.senderThreads) },
                                        )
                                    }
                                }
                            }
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
                            val calls0 = cell.shim.sendCalls.get()
                            val datagrams0 = cell.shim.sent.get()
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
                            cell.datagramsPerCall += (cell.shim.sent.get() - datagrams0).toDouble() / (cell.shim.sendCalls.get() - calls0)
                        }
                    }
                    for (cell in cells) {
                        say(
                            "[batch] %-38s MiB/s %s | process CPU ms/MiB %s | sender loops CPU ms/MiB %s | caller CPU ms/MiB %s | datagrams per sender send call %s"
                                .format(
                                    cell.name,
                                    MeasureKit.spread(cell.mibPerSecond),
                                    MeasureKit.spread(cell.cpuPerMib),
                                    MeasureKit.spread(cell.loopCpuPerMib),
                                    MeasureKit.spread(cell.callerCpuPerMib),
                                    MeasureKit.spread(cell.datagramsPerCall),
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
    }

    private suspend fun sendAll(
        send: QuicSendStream,
        count: Int,
    ) {
        var i = 0
        while (i < count) {
            when (val sent = send.seam.tryWriteValue(PAYLOAD, Bytes)) {
                StreamSend.Queued -> i++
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
        ): WireSize = WireSize.exact(value.size.bytes)
    }

    private companion object {
        const val MIB = 1024 * 1024
        const val VALUE = 64 * 1024
        const val PROFILED_ROUNDS = 20
        val PAYLOAD = ByteArray(VALUE) { (it * 7 + 3).toByte() }

        /** A download's request: one byte. */
        val REQUEST = byteArrayOf('D'.code.toByte())

        val options =
            coreTestOptions
                .withIdleTimeout((IdleTimeout.After.of(60.seconds) as IdleTimeout.After.Made.Ok).timeout)
                .withFlowControl(
                    FlowControl.Default
                        .withInitialMaxData((64L * MIB).bytes)
                        .withInitialMaxStreamDataBidiLocal((16L * MIB).bytes)
                        .withInitialMaxStreamDataBidiRemote((16L * MIB).bytes),
                )
    }
}
