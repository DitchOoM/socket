@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, InternalIoApi::class)

package com.ditchoom.tcp.bench

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.ByteLink
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkReads
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.drive
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.Watch
import com.ditchoom.tcp.AdaptiveReadSize
import com.ditchoom.tcp.ByteStreamLink
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.TcpOptions
import com.ditchoom.tcp.TcpReads
import com.ditchoom.tcp.TlsServerConfig
import com.ditchoom.tcp.bind
import com.ditchoom.tcp.internal.seat.ChunkSource
import com.ditchoom.tcp.internal.seat.PlainChunks
import com.ditchoom.tcp.internal.seat.TcpSeat
import com.ditchoom.tcp.internal.seat.Whose
import com.ditchoom.tcp.internal.seat.sharedSeatReads
import com.ditchoom.tcp.internal.seat.unsentLimitOf
import com.ditchoom.tcp.sansio.onOnePumpThread
import com.ditchoom.tcp.sessionLimits
import com.ditchoom.tcp.testServerIdentity
import com.ditchoom.tcp.writeGroupWithin
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream
import java.lang.management.ManagementFactory
import java.net.InetSocketAddress
import java.net.Socket
import java.net.StandardSocketOptions
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import kotlin.system.exitProcess
import kotlin.time.Duration

/**
 * What a session pumped over an accepted connection costs its SERVER, and what one more copy of every read costs it: the
 * server is a process of its own, so its CPU and allocation are its alone. Not a test: a `main` run by hand on the jvmTest
 * classpath.
 *
 * Client args: `plain|tls`, the server's arm, seconds a cell, warm-up seconds a cell, sizes (`128,4096,65536`), shapes
 * (`echo,bulk`). `-Dbench.server=<command prefix and JVM flags, split at spaces>` starts the server (`taskset -c 8-11 java -Xmx1g`).
 *
 * Arms: `base` is the link as it ships; `copyN` copies every read N more times into memory of the same kind. Two are a link made
 * here on a bare seat (plain only): `seatcopy` reads the seat's buffer and copies it, `direct` has the seat's channel read
 * straight into the pump's chunk. Their difference is what a link with no copy could gain. `onepump` is `base` with the pump's
 * three coroutines on one thread at a time, as a dialled connection's pump runs and an accepted one's does not.
 *
 * One line a cell: `RESULT tls arm shape size ops/s MiB/s p50us p99us srvCpuUsPerOp srvCpuNsPerByte srvAllocPerOp srvReadsPerOp`.
 */
fun main(args: Array<String>) {
    if (args[0] == "server") return LinkReadServer(args[1] == "tls", args[2]).run()
    val tls = args[0] == "tls"
    val arm = args[1]
    val seconds = args[2].toDouble()
    val warm = args[3].toDouble()
    val sizes = args.getOrElse(4) { "128,4096,65536" }.split(',').map { it.toInt() }
    val shapes = args.getOrElse(5) { "echo,bulk" }.split(',')
    val command =
        System.getProperty("bench.server", "java").split(' ') +
            listOf("-cp", System.getProperty("java.class.path"), "com.ditchoom.tcp.bench.LinkReadBenchKt", "server", args[0], arm)
    val server = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    try {
        val said = server.inputStream.bufferedReader()
        val port = said.readLine().toInt()
        val counters = { counters(server, said) }
        for (shape in shapes) {
            for (size in sizes) {
                cell(tls, port, shape, size, warm, counters)
                val cell = cell(tls, port, shape, size, seconds, counters)
                println("RESULT ${args[0]} $arm $shape $size $cell")
            }
        }
    } finally {
        server.outputStream.close()
        server.waitFor()
    }
    exitProcess(0)
}

/** The server's totals so far: CPU ns, bytes allocated, bytes read, reads. */
private fun counters(
    server: Process,
    said: java.io.BufferedReader,
): List<Long> {
    server.outputStream.write('\n'.code)
    server.outputStream.flush()
    return said.readLine().split(' ').map { it.toLong() }
}

private fun cell(
    tls: Boolean,
    port: Int,
    shape: String,
    size: Int,
    seconds: Double,
    counters: () -> List<Long>,
): String {
    val socket: Socket = if (tls) trustingAll.socketFactory.createSocket("127.0.0.1", port) else Socket("127.0.0.1", port)
    socket.tcpNoDelay = true
    socket.use {
        val out = socket.getOutputStream()
        val input = socket.getInputStream()
        out.write(if (shape == "echo") 'e'.code else 'b'.code)
        val message = ByteArray(size) { 7 }
        val back = ByteArray(size)
        val samples = LongArray(4_000_000)
        val before = counters()
        val start = System.nanoTime()
        val until = start + (seconds * 1e9).toLong()
        var ops = 0
        while (true) {
            val t0 = System.nanoTime()
            if (t0 >= until || ops == samples.size) break
            out.write(message)
            if (shape == "echo") input.exactly(back)
            samples[ops++] = System.nanoTime() - t0
        }
        if (shape == "bulk") finish(out, input, size)
        val took = (System.nanoTime() - start) / 1e9
        val after = counters()
        val used = after.zip(before) { a, b -> a - b }
        samples.sort(0, ops)
        val sent = ops.toLong() * size
        return "%.0f %.1f %.1f %.1f %.2f %.3f %.0f %.2f".format(
            ops / took,
            sent / took / (1 shl 20),
            samples[ops / 2] / 1e3,
            samples[(ops * 99L / 100).toInt()] / 1e3,
            used[0] / 1e3 / ops,
            used[0].toDouble() / sent,
            used[1].toDouble() / ops,
            used[3].toDouble() / ops,
        )
    }
}

/** A bulk cell ends when the server has read everything: a last byte of another value asks for one byte back. */
private fun finish(
    out: OutputStream,
    input: InputStream,
    size: Int,
) {
    out.write(ByteArray(minOf(size, 1)) { 1 })
    check(input.read() == 1) { "the server did not answer the end" }
}

private fun InputStream.exactly(into: ByteArray) {
    var n = 0
    while (n < into.size) {
        val r = read(into, n, into.size - n)
        check(r >= 0) { "the echo ended" }
        n += r
    }
}

internal val trustingAll: SSLContext by lazy {
    SSLContext.getInstance("TLS").apply {
        init(
            null,
            arrayOf(
                object : X509TrustManager {
                    override fun checkClientTrusted(
                        chain: Array<out X509Certificate>?,
                        authType: String?,
                    ) = Unit

                    override fun checkServerTrusted(
                        chain: Array<out X509Certificate>?,
                        authType: String?,
                    ) = Unit

                    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                },
            ),
            null,
        )
    }
}

private class LinkReadServer(
    private val tls: Boolean,
    private val arm: String,
) {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private val system = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
    private val bytes = AtomicLong()
    private val reads = AtomicLong()

    fun run() =
        runBlocking {
            val config = TransportConfig.Default
            if (arm == "seatcopy" || arm == "direct") return@runBlocking onBareSeats(config)
            val options = TcpOptions.Default.withNoDelay()
            val at = BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral)
            val server =
                if (tls) {
                    TcpConfig.server(config, tls = TlsServerConfig.of(testServerIdentity()), options = options)
                } else {
                    TcpConfig.server(config, options = options)
                }
            val backlog = (Backlog.AtMost.of(16) as Backlog.AtMost.Made.Ok).backlog
            val bound = TcpListener.bind(at, server, backlog).orReturn { error("not bound: $it") }
            launch(Dispatchers.Default) {
                bound.serve {
                    Session(EchoOrSink, Limits.Default, Reconnect.Never).runOn(
                        BenchTransport(
                            armed(this),
                            config,
                            arm == "onepump",
                        ),
                    )
                }
            }
            println(bound.port.number)
            answerCounters()
        }

    private fun answerCounters() {
        thread(name = "bench-counters") {
            while (System.`in`.read() >= 0) {
                val allocated = threads.getThreadAllocatedBytes(threads.allThreadIds).filter { it >= 0 }.sum()
                println("${system.processCpuTime} $allocated ${bytes.get()} ${reads.get()}")
            }
            exitProcess(0)
        }
    }

    private suspend fun onBareSeats(config: TransportConfig) {
        val listener = ServerSocketChannel.open()
        listener.bind(InetSocketAddress("127.0.0.1", 0))
        println(listener.socket().localPort)
        answerCounters()
        val scope = CoroutineScope(Dispatchers.Default)
        while (true) {
            val channel = withContext(Dispatchers.IO) { listener.accept() }
            channel.configureBlocking(false)
            channel.setOption(StandardSocketOptions.TCP_NODELAY, true)
            val link = CopyingLink(BareSeatLink(channel, arm == "direct"), 0, bytes, reads)
            scope.launch {
                val closed = Session(EchoOrSink, Limits.Default, Reconnect.Never).runOn(BenchTransport(link, config))
                if (closed.last !== End.PeerFinished) System.err.println("the session ended with ${closed.last}")
            }
        }
    }

    private fun armed(socket: TcpConnection): ByteLink {
        val base = ByteStreamLink(socket)
        return when {
            arm == "base" || arm == "onepump" -> CopyingLink(base, 0, bytes, reads)
            arm.startsWith("copy") -> CopyingLink(base, arm.removePrefix("copy").toInt(), bytes, reads)
            else -> error("no arm $arm")
        }
    }
}

/** The unsent limit tells a connection's reads of itself; a bare seat has none. */
private object NoReads : ChunkReads {
    override suspend fun next(deadline: Duration): Any = error("a bare seat has no scoped reads")

    override fun giveBack(bytes: ReadBuffer) = Unit
}

/** A seat with no connection above it, as a link: reads into the pump's chunk itself ([direct]) or into its own buffer, then copied. */
private class BareSeatLink(
    channel: SocketChannel,
    private val direct: Boolean,
) : ByteLink {
    private lateinit var view: PlatformBuffer
    private val pooled =
        PlainChunks(sharedSeatReads, AdaptiveReadSize(TransportConfig.Default.io.readBufferSize)).also { it.readFor(Whose.Librarys) }
    private val lent =
        object : ChunkSource {
            override fun take(): PlatformBuffer = view.also { it.resetForWrite() }

            override fun giveBack(buffer: PlatformBuffer) = Unit
        }
    private val seat = TcpSeat(channel, TcpSeat.loops.next(), unsentLimitOf(channel, TcpReads(NoReads)), if (direct) lent else pooled)

    override val info: LinkInfo get() = LinkInfo.ByteStream

    override suspend fun read(
        into: WriteBuffer,
        to: LinkReads,
    ) {
        try {
            if (direct) {
                val chunk = into as PlatformBuffer
                view = chunk.slice()
                val n = seat.reader.read { EndOfPeer() }.remaining()
                chunk.position(chunk.position() + n)
                view.freeIfNeeded()
                to.bytes(n)
            } else {
                val bytes = seat.reader.read { EndOfPeer() }
                val n = minOf(into.remaining(), bytes.remaining())
                into.write(bytes, bytes.position(), n)
                bytes.position(bytes.position() + n)
                if (bytes.hasRemaining()) seat.reader.unread(bytes) else pooled.giveBack(bytes)
                to.bytes(n)
            }
        } catch (_: EndOfPeer) {
            to.finished()
        }
    }

    override suspend fun write(
        segments: List<ReadBuffer>,
        to: LinkWrites,
    ) {
        val jvm = segments.map { it.unwrapFully() }
        if (jvm.size == 1) {
            while (jvm[0].hasRemaining()) seat.writer.write(jvm[0])
        } else {
            seat.writer.writeGroupWithin(jvm, Duration.INFINITE, MonotonicClock)
        }
        to.written()
    }

    override suspend fun finish(to: LinkWrites) {
        seat.channel.endOutput()
        to.written()
    }

    override fun stop(code: EndCode) = Unit

    override suspend fun abort(code: EndCode) = close()

    override suspend fun close() {
        seat.close()
        seat.closeChannelFromCaller()
    }

    private class EndOfPeer : RuntimeException()
}

/** [link] with every read counted, and copied [extra] more times. */
private class CopyingLink(
    private val link: ByteLink,
    private val extra: Int,
    private val bytes: AtomicLong,
    private val reads: AtomicLong,
) : ByteLink by link,
    LinkReads {
    // Two, taken in turn, as the pump's own chunks are.
    private val scratch = Array(2) { BufferFactory.Default.allocate((64 * 1024).bytes) }
    private var turn = 0
    private lateinit var into: PlatformBuffer
    private lateinit var to: LinkReads

    override suspend fun read(
        into: WriteBuffer,
        to: LinkReads,
    ) {
        this.into = into as PlatformBuffer
        this.to = to
        link.read(into, this)
    }

    override fun bytes(count: Int) {
        bytes.addAndGet(count.toLong())
        reads.incrementAndGet()
        repeat(extra) {
            val copy = scratch[turn++ and 1]
            copy.resetForWrite()
            copy.write(into as ReadBuffer, into.position() - count, count)
        }
        to.bytes(count)
    }

    override fun finished() = to.finished()

    override fun ended(end: End) = to.ended(end)
}

/** An accepted connection's transport (as `TcpConnection.transport`) over a link of the bench's. */
private class BenchTransport(
    private val link: ByteLink,
    private val config: TransportConfig,
    private val onePump: Boolean = false,
) : Transport {
    override val clock: Clock get() = config.clocks.monotonic

    override val memory: BufferFactory get() = config.bufferFactory

    override suspend fun run(session: Driven): Failure = if (onePump) onOnePumpThread { pump(session) } else pump(session)

    private suspend fun pump(session: Driven): Failure = drive(link, session, clock, config.sessionLimits(), config.io.readBufferSize)

    override fun watch(): Watch = config.watch
}

private object EchoOrSink : MachineFactory {
    override fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine = EchoOrSinkMachine()

    override fun verdict(end: Failure): Failure = end
}

/** The first byte says what it does: `e` sends every byte back by reference, `b` reads and drops until a byte 1, which it answers. */
private class EchoOrSinkMachine : Machine {
    private var mode = 0
    private var answers = 0
    private var finished = false
    private val owed = ArrayDeque<ByteSegments>()

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        val lent = input.bytes
        if (mode == 0 && lent.hasRemaining()) mode = lent.readByte().toInt()
        if (lent.hasRemaining()) {
            if (mode == 'e'.code) {
                owed.addLast(input.keep(lent.remaining()))
            } else {
                if (lent.get(lent.limit() - 1).toInt() == 1) answers++
                lent.position(lent.limit())
            }
        }
        if (mark == Mark.Finished) finished = true
        return Want.More
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        while (answers > 0) {
            out.buffer().writeByte(1)
            answers--
        }
        while (owed.isNotEmpty()) {
            if (out.link(owed.first(), Mark.None) == Put.Full) return Next.Idle
            owed.removeFirst()
        }
        if (finished) {
            finished = false
            out.cut(Mark.Finished)
        }
        return Next.Idle
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) {
        while (owed.isNotEmpty()) owed.removeFirst().close()
    }
}
