@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, InternalIoApi::class)

package com.ditchoom.tcp.bench

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.drive
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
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
import com.ditchoom.tcp.ByteStreamLink
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.TcpOptions
import com.ditchoom.tcp.TlsServerConfig
import com.ditchoom.tcp.bind
import com.ditchoom.tcp.sansio.onOnePumpThread
import com.ditchoom.tcp.sessionLimits
import com.ditchoom.tcp.testServerIdentity
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.BufferedReader
import java.io.InputStream
import java.lang.management.ManagementFactory
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Many accepted connections, each a session pumped on the shared pool: what the server's CPU and its answers' latency are when each pump's
 * coroutines spread over the pool (`spread`) and when they take turns on one view of it (`onepump`, as `TcpConnection.transport` pumps).
 * The server is a process of its own. Every connection is open before anything is timed. Not a test: a `main` run by hand on the jvmTest classpath.
 *
 * Args: `plain|tls`, arm, seconds a cell, warm-up seconds a cell, connections (`1,100,1000`), sizes (`128,4096,65536`), shapes
 * (`echo,bulk,mixed`). `-Dbench.server=<command prefix and JVM flags, split at spaces>` starts the server.
 *
 * Every connection has one message out at a time. `echo` answers it, `bulk` drops it (a write waits only for room), and in `mixed` every
 * tenth message of a connection holds the pump for 1 ms before it is answered.
 *
 * One line a cell: `RESULT tls arm connections shape size ops/s MiB/s p50us p99us p999us maxus srvCpuUsPerOp srvCpuNsPerByte srvAllocPerOp
 * srvThreads heapPerConnection`; `mixed` has two, `mixed` for the messages with no work and `mixedwork` for those with it (CPU over both).
 */
fun main(args: Array<String>) {
    if (args[0] == "server") return PumpLoadServer(args[1] == "tls", args[2] == "onepump").run()
    val seconds = args[2].toDouble()
    val warm = args[3].toDouble()
    val command =
        System.getProperty("bench.server", "java").split(' ') +
            listOf("-cp", System.getProperty("java.class.path"), "com.ditchoom.tcp.bench.PumpLoadBenchKt", "server", args[0], args[1])
    val process = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    val server = Served(process, process.inputStream.bufferedReader())
    try {
        val port = server.said.readLine().toInt()
        for (count in args[4].split(',').map { it.toInt() }) {
            val empty = server.ask('g')[0]
            val peers = List(count) { Peer(open(args[0] == "tls", port)) }
            peers.forEach { it.trip(ECHO, ByteArray(HEADER + 1)) }
            val heap = (server.ask('g')[0] - empty) / count
            for (shape in args[6].split(',')) {
                for (size in args[5].split(',').map { it.toInt() }) {
                    if (shape == "mixed" && (size != MIXED_SIZE || count == 1)) continue
                    cell(server, peers, shape, size, warm)
                    for (line in cell(server, peers, shape, size, seconds)) println("RESULT ${args[0]} ${args[1]} $count $line $heap")
                }
            }
            peers.forEach { it.reset() }
        }
    } finally {
        process.outputStream.close()
        process.waitFor()
    }
    exitProcess(0)
}

private class Served(
    private val process: Process,
    val said: BufferedReader,
) {
    /** `c`: CPU ns, bytes allocated, live threads. `g`: heap in use after a collection. */
    fun ask(what: Char): List<Long> {
        process.outputStream.write(what.code)
        process.outputStream.flush()
        return said.readLine().split(' ').map { it.toLong() }
    }
}

private fun open(
    tls: Boolean,
    port: Int,
): Socket =
    (if (tls) trustingAll.socketFactory.createSocket("127.0.0.1", port) else Socket("127.0.0.1", port)).also {
        it.tcpNoDelay = true
    }

/** One client connection: one message out at a time. */
private class Peer(
    private val socket: Socket,
) {
    private val out = socket.getOutputStream()
    private val input: InputStream = socket.getInputStream()
    private var trips = 0
    var plain = Samples()
    var worked = Samples()

    fun trip(
        kind: Int,
        message: ByteArray,
    ) {
        val payload = message.size - HEADER
        ByteBuffer.wrap(message).putInt(kind).putInt(payload)
        out.write(message)
        val answer =
            if (kind == SINK) {
                0
            } else if (kind == SINK_AND_ANSWER) {
                1
            } else {
                payload
            }
        var n = 0
        while (n < answer) {
            val r = input.read(message, 0, minOf(message.size, answer - n))
            check(r >= 0) { "the answer ended" }
            n += r
        }
    }

    fun run(
        shape: String,
        size: Int,
        until: Long,
    ) {
        plain = Samples()
        worked = Samples()
        val message = ByteArray(HEADER + size)
        while (true) {
            val began = System.nanoTime()
            if (began >= until) break
            val works = shape == "mixed" && trips++ % WORK_EVERY == 0
            trip(
                if (shape == "bulk") {
                    SINK
                } else if (works) {
                    ECHO_AFTER_WORK
                } else {
                    ECHO
                },
                message,
            )
            (if (works) worked else plain).add(System.nanoTime() - began)
        }
        // The server has read everything before its CPU is read.
        if (shape == "bulk") trip(SINK_AND_ANSWER, message)
    }

    /** A reset, so a thousand closed connections leave no port waiting. */
    fun reset() {
        socket.setSoLinger(true, 0)
        socket.close()
    }
}

private class Samples {
    var values = LongArray(1024)
        private set
    var count = 0
        private set

    fun add(value: Long) {
        if (count == values.size) values = values.copyOf(count * 2)
        values[count++] = value
    }
}

/** One thread a connection, kept between cells. */
private val clients = Executors.newCachedThreadPool()

private fun cell(
    server: Served,
    peers: List<Peer>,
    shape: String,
    size: Int,
    seconds: Double,
): List<String> {
    val go = CountDownLatch(1)
    val done = CountDownLatch(peers.size)
    val threw = AtomicReference<Throwable?>(null)
    var until = 0L
    for (peer in peers) {
        clients.execute {
            try {
                go.await()
                peer.run(shape, size, until)
            } catch (e: Throwable) {
                threw.compareAndSet(null, e)
            } finally {
                done.countDown()
            }
        }
    }
    val before = server.ask('c')
    val start = System.nanoTime()
    until = start + (seconds * 1e9).toLong()
    go.countDown()
    done.await()
    threw.get()?.let { throw it }
    val took = (System.nanoTime() - start) / 1e9
    val after = server.ask('c')
    val ops = peers.sumOf { it.plain.count + it.worked.count }
    val cpu = (after[0] - before[0]).toDouble()
    val costs = "%.2f %.3f %.0f %d".format(cpu / 1e3 / ops, cpu / ops / size, (after[1] - before[1]).toDouble() / ops, after[2])
    val lines = mutableListOf("$shape $size ${latency(peers.map { it.plain }, size, took)} $costs")
    if (shape == "mixed") lines += "mixedwork $size ${latency(peers.map { it.worked }, size, took)} $costs"
    return lines
}

private fun latency(
    samples: List<Samples>,
    size: Int,
    took: Double,
): String {
    val all = LongArray(samples.sumOf { it.count })
    var at = 0
    for (s in samples) {
        s.values.copyInto(all, at, 0, s.count)
        at += s.count
    }
    all.sort()

    fun us(share: Double) = all[(all.size * share).toInt().coerceAtMost(all.size - 1)] / 1e3
    val rate = all.size / took
    return "%.0f %.1f %.1f %.1f %.1f %.1f".format(rate, rate * size / (1 shl 20), us(0.5), us(0.99), us(0.999), all.last() / 1e3)
}

private class PumpLoadServer(
    private val tls: Boolean,
    private val onePump: Boolean,
) {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private val system = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
    private val memory = ManagementFactory.getMemoryMXBean()

    fun run() =
        runBlocking {
            val config = TransportConfig.Default
            val options = TcpOptions.Default.withNoDelay()
            val server =
                if (tls) {
                    TcpConfig.server(config, tls = TlsServerConfig.of(testServerIdentity()), options = options)
                } else {
                    TcpConfig.server(config, options = options)
                }
            val backlog = (Backlog.AtMost.of(1024) as Backlog.AtMost.Made.Ok).backlog
            val bound =
                TcpListener
                    .bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), server, backlog)
                    .orReturn { error("not bound: $it") }
            launch(Dispatchers.Default) {
                bound.serve { Session(Framed, Limits.Default, Reconnect.Never).runOn(PumpedOver(this, config, onePump)) }
            }
            println(bound.port.number)
            thread(name = "bench-counters") { answer() }
            Unit
        }

    private fun answer() {
        while (true) {
            when (System.`in`.read()) {
                'c'.code -> {
                    val allocated = threads.getThreadAllocatedBytes(threads.allThreadIds).filter { it >= 0 }.sum()
                    println("${system.processCpuTime} $allocated ${threads.threadCount}")
                }
                'g'.code -> {
                    repeat(3) { System.gc() }
                    println(memory.heapMemoryUsage.used)
                }
                else -> exitProcess(0)
            }
        }
    }
}

/** An accepted connection's transport, pumped either way: what `TcpConnection.transport` does, but for the arm. */
private class PumpedOver(
    private val socket: TcpConnection,
    private val config: TransportConfig,
    private val onePump: Boolean,
) : Transport {
    override val clock: Clock get() = config.clocks.monotonic

    override val memory: BufferFactory get() = config.bufferFactory

    override suspend fun run(session: Driven): Failure = if (onePump) onOnePumpThread { pump(session) } else pump(session)

    private suspend fun pump(session: Driven): Failure =
        drive(ByteStreamLink(socket), session, clock, config.sessionLimits(), config.io.readBufferSize, memory)

    override fun watch(): Watch = config.watch
}

private object Framed : MachineFactory {
    override fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine = FramedMachine()

    override fun verdict(end: Failure): Failure = end
}

/** Messages of a kind, a length and that many bytes: answered by reference, answered after 1 ms of work, or dropped. */
private class FramedMachine : Machine {
    private var kind = 0
    private var left = 0
    private var answers = 0
    private var finished = false
    private val owed = ArrayDeque<ByteSegments>()

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        val lent = input.bytes
        if (mark == Mark.Finished) finished = true
        while (true) {
            if (left == 0) {
                if (lent.remaining() < HEADER) return if (finished) Want.More else Want.atLeast(HEADER.bytes)
                kind = lent.readInt()
                left = lent.readInt()
                if (kind == ECHO_AFTER_WORK) work()
            }
            val part = minOf(left, lent.remaining())
            if (part == 0) return Want.More
            left -= part
            if (kind == SINK || kind == SINK_AND_ANSWER) {
                lent.position(lent.position() + part)
                if (left == 0 && kind == SINK_AND_ANSWER) answers++
            } else {
                owed.addLast(input.keep(part))
            }
        }
    }

    private fun work() {
        val until = System.nanoTime() + WORK_NANOS
        while (System.nanoTime() < until) Thread.onSpinWait()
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

private const val HEADER = 8
private const val ECHO = 1
private const val ECHO_AFTER_WORK = 2
private const val SINK = 3
private const val SINK_AND_ANSWER = 4
private const val WORK_EVERY = 10
private const val WORK_NANOS = 1_000_000L
private const val MIXED_SIZE = 4096
