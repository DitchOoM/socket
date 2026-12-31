package com.ditchoom.quic.quiche

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.ClientMigration
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.fold
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.read
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * MEASUREMENT, not a gate: bulk between two processes, on two machines, with the sending end's datagrams batched
 * ([UdpBatching.Newest], or the mode `MEASURE_LAN_BATCHED` names) against one datagram per call ([UdpBatching.OneDatagramPerCall]); the receiving end always
 * batches. The server serves `MEASURE_LAN_PORT` batched and the next port unbatched, until a client asks it to stop or
 * `MEASURE_LAN_MINUTES` pass. The client runs each cell once a round, in alternating order, and drops the first
 * `MEASURE_WARMUP` rounds. Per cell: MiB/s and each end's process CPU ms per MiB, the server's asked for over a stream
 * before and after the cell. On a wire the link caps MiB/s, so the sender's CPU per MiB is the measure.
 * Run with `MEASURE_LAN=server` (`MEASURE_LAN_BIND`, `MEASURE_LAN_PORT`, `MEASURE_LAN_MINUTES`) and `MEASURE_LAN=client`
 * (`MEASURE_LAN_HOST`, `MEASURE_LAN_PORT`, `MEASURE_DIRECTION=upload|download|both`, `MEASURE_ROUNDS`, `MEASURE_WARMUP`,
 * `MEASURE_MIB`, `MEASURE_LAN_STOP=1` to stop the server at the end).
 */
class BatchedSendLanMeasurement {
    /** Which end sends the bulk. */
    private enum class Direction { Upload, Download }

    /** What a client's stream asks of the server, by its first byte. */
    private enum class Ask(
        val tag: Byte,
    ) {
        Download('D'.code.toByte()),
        ProcessCpu('C'.code.toByte()),
        Stop('S'.code.toByte()),
    }

    private class Cell(
        val direction: Direction,
        val mode: UdpBatching,
        val connection: QuicConnection,
    ) {
        val mibPerSecond = ArrayList<Double>()
        val senderCpuPerMib = ArrayList<Double>()
        val receiverCpuPerMib = ArrayList<Double>()
        val name get() = "${direction.name.lowercase()}, sender $mode"
    }

    private val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean

    @Test
    fun lan() {
        when (System.getenv("MEASURE_LAN")) {
            "server" -> serve()
            "client" -> measure()
            else -> return
        }
    }

    private fun serve() {
        val port = System.getenv("MEASURE_LAN_PORT")?.toInt() ?: DEFAULT_PORT
        val bind = System.getenv("MEASURE_LAN_BIND") ?: "::"
        val minutes = System.getenv("MEASURE_LAN_MINUTES")?.toLong() ?: 60
        val stopped = CompletableDeferred<Unit>()
        recordedBlocking(Dispatchers.IO) {
            val listeners =
                listOf(batched, UdpBatching.OneDatagramPerCall).mapIndexed { offset, mode ->
                    when (
                        val served =
                            serveQuic(
                                platformTlsConfig(),
                                options.withUdpBatching(mode).forServer(),
                                BindTo.at(
                                    IpAddress(bind),
                                    LocalPort.At(
                                        Port(
                                            port + offset,
                                        ),
                                    ),
                                ),
                            )
                    ) {
                        is QuicServe.Serving -> served.value
                        is QuicServe.NotServing -> fail("port ${port + offset} ($mode) not served: $served")
                    }
                }
            val jobs =
                listeners.map { listener ->
                    launch {
                        listener.serve {
                            val connection = this
                            connection.acceptEachStream { answer(connection, this, stopped) }
                        }
                    }
                }
            println(
                "[lan] READY ${System.getProperty(
                    "os.name",
                )} ${Runtime.getRuntime().availableProcessors()} cpus, ports $port and ${port + 1}",
            )
            withTimeoutOrNull(minutes.minutes) { stopped.await() }
            jobs.forEach { it.cancel() }
            listeners.forEach { it.closeAll() }
        }
    }

    private suspend fun answer(
        connection: QuicConnection,
        incoming: QuicIncomingStream,
        stopped: CompletableDeferred<Unit>,
    ) {
        val (send, receive) = incoming as QuicStream
        val head = ByteArray(HEAD)
        var bytes = 0L
        drain(receive) { chunk ->
            while (chunk.remaining() > 0 && bytes < HEAD) head[(bytes++).toInt()] = chunk.readByte()
            bytes += chunk.remaining()
            chunk.position(chunk.limit())
        }
        if (bytes < HEAD) {
            when (head[0]) {
                Ask.Download.tag -> push(connection, send, (bytes(head, 1, 4) * MIB))
                Ask.ProcessCpu.tag -> reply(connection, send, os.processCpuTime)
                Ask.Stop.tag -> stopped.complete(Unit)
                else -> fail("unknown ask ${head[0]} of $bytes B")
            }
        }
        send.closeWrite()
    }

    private fun measure() {
        val host = System.getenv("MEASURE_LAN_HOST") ?: fail("MEASURE_LAN_HOST is the server's address")
        val port = System.getenv("MEASURE_LAN_PORT")?.toInt() ?: DEFAULT_PORT
        val rounds = System.getenv("MEASURE_ROUNDS")?.toIntOrNull() ?: 9
        val warmUp = System.getenv("MEASURE_WARMUP")?.toIntOrNull() ?: 2
        val mib = System.getenv("MEASURE_MIB")?.toIntOrNull() ?: 256
        val directions =
            when (val asked = System.getenv("MEASURE_DIRECTION") ?: "both") {
                "upload" -> listOf(Direction.Upload)
                "download" -> listOf(Direction.Download)
                "both" -> Direction.entries
                else -> fail("MEASURE_DIRECTION is upload, download or both, not $asked")
            }
        val report = StringBuilder()

        fun say(line: String) {
            println(line)
            report.appendLine(line)
        }
        recordedBlocking(Dispatchers.IO) {
            val connections = HashMap<Pair<UdpBatching, Int>, QuicConnection>()

            suspend fun connection(
                clientMode: UdpBatching,
                serverPort: Int,
            ): QuicConnection =
                connections.getOrPut(clientMode to serverPort) {
                    when (val connect = connectQuic(Dial(host, serverPort), options.withUdpBatching(clientMode), timeout = 30.seconds)) {
                        is QuicConnect.Connected -> connect.value
                        is QuicConnect.NotConnected -> fail("no connection to $host:$serverPort: $connect")
                    }
                }
            val modes = listOf(batched, UdpBatching.OneDatagramPerCall)
            val cells =
                directions.flatMap { direction ->
                    modes.mapIndexed { offset, mode ->
                        when (direction) {
                            Direction.Upload -> Cell(direction, mode, connection(mode, port))
                            Direction.Download -> Cell(direction, mode, connection(UdpBatching.Newest, port + offset))
                        }
                    }
                }
            say(
                "[lan] client ${System.getProperty(
                    "os.name",
                )} ${Runtime.getRuntime().availableProcessors()} cpus to $port; $mib MiB per cell, $rounds rounds, first $warmUp dropped",
            )
            for (round in 0 until rounds) {
                for (cell in if (round % 2 == 0) cells else cells.reversed()) {
                    val server0 = serverCpu(cell.connection)
                    val client0 = os.processCpuTime
                    val t0 = System.nanoTime()
                    when (cell.direction) {
                        Direction.Upload -> upload(cell.connection, mib)
                        Direction.Download -> download(cell.connection, mib)
                    }
                    val seconds = (System.nanoTime() - t0) / 1e9
                    val client = (os.processCpuTime - client0) / 1e6 / mib
                    val server = (serverCpu(cell.connection) - server0) / 1e6 / mib
                    val (sender, receiver) = if (cell.direction == Direction.Upload) client to server else server to client
                    say(
                        "[lan] round $round %-36s %.1f MiB/s sender %.2f receiver %.2f CPU ms/MiB".format(
                            cell.name,
                            mib / seconds,
                            sender,
                            receiver,
                        ),
                    )
                    if (round < warmUp) continue
                    cell.mibPerSecond += mib / seconds
                    cell.senderCpuPerMib += sender
                    cell.receiverCpuPerMib += receiver
                }
            }
            for (cell in cells) {
                say(
                    "[lan] %-36s MiB/s %s | sender CPU ms/MiB %s | receiver CPU ms/MiB %s"
                        .format(cell.name, spread(cell.mibPerSecond), spread(cell.senderCpuPerMib), spread(cell.receiverCpuPerMib)),
                )
            }
            if (System.getenv("MEASURE_LAN_STOP") == "1") ask(cells.first().connection, Ask.Stop, 0)
            connections.values.map { launch { it.close() } }.forEach { it.join() }
        }
        File("build/batched-send").mkdirs()
        File("build/batched-send/lan-report.txt").writeText(report.toString())
    }

    private suspend fun upload(
        connection: QuicConnection,
        mib: Int,
    ) {
        val (send, receive) = connection.open().getOrElse { fail("no stream: $it") }
        push(connection, send, mib.toLong() * MIB)
        send.closeWrite()
        drain(receive) { it.position(it.limit()) }
    }

    private suspend fun download(
        connection: QuicConnection,
        mib: Int,
    ) {
        var got = 0L
        ask(connection, Ask.Download, mib) { chunk ->
            got += chunk.remaining()
            chunk.position(chunk.limit())
        }
        if (got != mib.toLong() * MIB) fail("downloaded $got B of ${mib.toLong() * MIB}")
    }

    private suspend fun serverCpu(connection: QuicConnection): Long {
        var value = 0L
        ask(connection, Ask.ProcessCpu, 0) { chunk ->
            while (chunk.remaining() > 0) value = (value shl 8) or (chunk.readByte().toLong() and 0xFF)
        }
        return value
    }

    /** Asks [what] with [argument], then reads the answer through [onChunk] to the server's FIN. */
    private suspend fun ask(
        connection: QuicConnection,
        what: Ask,
        argument: Int,
        onChunk: (com.ditchoom.buffer.ReadBuffer) -> Unit = { it.position(it.limit()) },
    ) {
        val (send, receive) = connection.open().getOrElse { fail("no stream: $it") }
        val request = connection.bufferFactory.allocate(5.bytes)
        try {
            request.writeByte(what.tag)
            request.writeInt(argument)
            request.resetForRead()
            send.seam.write(request, policy = Deadline.Within(IO_TIMEOUT))
        } finally {
            request.freeIfNeeded()
        }
        send.closeWrite()
        drain(receive, onChunk)
    }

    private suspend fun reply(
        connection: QuicConnection,
        send: QuicSendStream,
        value: Long,
    ) {
        val buffer = connection.bufferFactory.allocate(8.bytes)
        try {
            buffer.writeLong(value)
            buffer.resetForRead()
            send.seam.write(buffer, policy = Deadline.Within(IO_TIMEOUT))
        } finally {
            buffer.freeIfNeeded()
        }
    }

    /** Writes [bytes] from one filled chunk rewound each time: the transport is measured, not the filling. */
    private suspend fun push(
        connection: QuicConnection,
        send: QuicSendStream,
        bytes: Long,
    ) {
        val chunk = connection.bufferFactory.allocate(CHUNK.bytes)
        try {
            repeat(CHUNK) { chunk.writeByte((it * 7 + 3).toByte()) }
            var left = bytes
            while (left > 0) {
                val n = minOf(left, CHUNK.toLong()).toInt()
                chunk.position(0)
                chunk.setLimit(n)
                send.seam.write(chunk, policy = Deadline.Within(IO_TIMEOUT))
                left -= n
            }
        } finally {
            chunk.freeIfNeeded()
        }
    }

    private suspend fun drain(
        receive: QuicReceiveStream,
        onChunk: (com.ditchoom.buffer.ReadBuffer) -> Unit,
    ) {
        val policy = Deadline.Within(IO_TIMEOUT)
        while (receive.seam.read(policy) { onChunk(it) }.fold({ true }, { false })) {
            // Each chunk is released when the block returns.
        }
    }

    private companion object {
        const val MIB = 1024L * 1024
        const val CHUNK = 64 * 1024
        const val DEFAULT_PORT = 47610

        /** A request is shorter than this; an upload is longer. */
        const val HEAD = 16
        val IO_TIMEOUT = 60.seconds

        /** The batched side of each pair; both ends of a run must name the same. */
        val batched = UdpBatching.valueOf(System.getenv("MEASURE_LAN_BATCHED") ?: UdpBatching.Newest.name)

        val options =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("bench")))
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(10.minutes) as IdleTimeout.After.Made.Ok).timeout)
                .withMigration(ClientMigration.Never)
                .withFlowControl(
                    FlowControl.Default
                        .withInitialMaxData((64L * MIB).bytes)
                        .withInitialMaxStreamDataBidiLocal((16L * MIB).bytes)
                        .withInitialMaxStreamDataBidiRemote((16L * MIB).bytes),
                ).withIncomingStreams(IncomingStreams.Accept(bidirectional = QuicStreamLimit(1_000_000u)))

        fun bytes(
            of: ByteArray,
            from: Int,
            count: Int,
        ): Long = (from until from + count).fold(0L) { value, i -> (value shl 8) or (of[i].toLong() and 0xFF) }

        fun spread(of: List<Double>): String {
            val sorted = of.sorted()
            return "%.2f [%.2f-%.2f]".format(sorted[sorted.size / 2], sorted.first(), sorted.last())
        }
    }
}
