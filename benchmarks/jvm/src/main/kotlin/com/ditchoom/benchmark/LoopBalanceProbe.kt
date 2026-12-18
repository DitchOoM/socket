@file:OptIn(InternalSocketApi::class, InternalIoApi::class, InternalQuicApi::class)

package com.ditchoom.benchmark

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.codec.ViewCodec
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.ChannelLoopGroup
import com.ditchoom.io.loop.LoopStopped
import com.ditchoom.io.loop.LoopTask
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.bind
import com.ditchoom.quic.connect
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.tcp.bind
import com.ditchoom.tcp.connect
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TcpFrameHandler
import com.ditchoom.transport.TcpListener
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.receiveFrames
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.ValueLayout
import java.lang.management.ManagementFactory
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread

// Loop balancing probe (measurement only; no library behaviour changes). Separate server and client processes, so the
// server can be pinned (taskset) on its own.
//
//   server tcp  HOST PORT          echo of 64-byte frames, handled in the loop's pass (receiveFrames + trySend)
//   server quic HOST PORT          QUIC sink/echo (one server loop by design)
//   client tcp-mix  HOST PORT HEAVY LIGHT SECONDS ORDER   ORDER = aligned | spread | random:SEED
//   client tcp-echo HOST PORT WARM TRIPS                  one connection, back-to-back round trips
//   client quic-bulk HOST PORT CONNS SECONDS              CONNS connections uploading 4 MiB streams back to back
//
// Control on PORT (plain TCP, line protocol): CPU, RESET (lag samples + thread CPU baseline), STATS, MAP.
// The data port is PORT+1.
//
// Server properties:
//   -Dprobe.lag=true        every 1 ms each TCP loop is handed a task; submit-to-run delay = lag (time ready work waits)
//   -Dprobe.loopQos=NAME    macOS: each TCP loop thread sets its own QoS (interactive|initiated|default|utility|background)
//                           through pthread_set_qos_class_self_np (FFM), the shape a library hint would use.
// Every loop task also samples the CPU number the loop ran on (macOS pthread_cpu_number_np, Linux sched_getcpu).

private const val FRAME = 64
private const val HEAVY_BIT = 1L shl 40
private const val CHUNK = 64 * 1024
private const val BULK_BYTES = 4 * 1024 * 1024

private class Frame(
    var seq: Long,
)

private open class FrameCodec :
    Codec<Frame>,
    FrameDetector {
    override val wireSize: WireSize = WireSize.exact(FRAME.bytes)

    override fun encode(
        buffer: WriteBuffer,
        value: Frame,
        context: EncodeContext,
    ) {
        buffer.writeInt(FRAME)
        buffer.writeLong(value.seq)
        repeat((FRAME - 12) / 4) { buffer.writeInt(0) }
    }

    override fun wireSize(
        value: Frame,
        context: EncodeContext,
    ): WireSize = WireSize.exact(FRAME.bytes)

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): Frame {
        buffer.readInt()
        val seq = buffer.readLong()
        buffer.position(buffer.position() + FRAME - 12)
        return Frame(seq)
    }

    override fun frameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): FrameSize =
        if (stream.available() < baseOffset + 4) FrameSize.NeedsMoreData else FrameSize.declared(0, stream.peekInt(baseOffset).toLong())
}

/** One per connection: the view is the connection's own. */
private class FrameViewCodec :
    FrameCodec(),
    ViewCodec<Frame> {
    private val view = Frame(0)

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): Frame {
        buffer.readInt()
        view.seq = buffer.readLong()
        buffer.position(buffer.position() + FRAME - 12)
        return view
    }
}

// ---------------------------------------------------------------------------------------------------------------- natives

private object Native {
    private val linker = Linker.nativeLinker()
    private val lookup = linker.defaultLookup()
    private val isMac = System.getProperty("os.name").lowercase().contains("mac")

    private val qos =
        if (isMac) {
            lookup.find("pthread_set_qos_class_self_np").map {
                linker.downcallHandle(it, FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT))
            }
        } else {
            java.util.Optional.empty()
        }

    private val macCpu =
        if (isMac) {
            lookup.find("pthread_cpu_number_np").map {
                linker.downcallHandle(it, FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
            }
        } else {
            java.util.Optional.empty()
        }

    private val linuxCpu =
        if (!isMac) {
            lookup.find("sched_getcpu").map {
                linker.downcallHandle(it, FunctionDescriptor.of(ValueLayout.JAVA_INT))
            }
        } else {
            java.util.Optional.empty()
        }

    /** QoS class constants from <sys/qos.h>. */
    fun qosOf(name: String): Int =
        when (name) {
            "interactive" -> 0x21
            "initiated" -> 0x19
            "default" -> 0x15
            "utility" -> 0x11
            "background" -> 0x09
            else -> error("qos $name")
        }

    fun setQos(name: String): Int = if (qos.isPresent) qos.get().invokeWithArguments(qosOf(name), 0) as Int else -1

    /** The CPU this thread runs on now, or -1. Not thread safe on macOS (one cell): call from one thread at a time per process is not guaranteed, so loop tasks only. */
    fun cpu(scratch: java.lang.foreign.MemorySegment): Int =
        when {
            macCpu.isPresent -> {
                macCpu.get().invokeWithArguments(scratch)
                scratch.get(ValueLayout.JAVA_LONG, 0).toInt()
            }
            linuxCpu.isPresent -> linuxCpu.get().invokeWithArguments() as Int
            else -> -1
        }

    fun scratch(): java.lang.foreign.MemorySegment =
        java.lang.foreign.Arena
            .global()
            .allocate(8)
}

// ---------------------------------------------------------------------------------------------------------------- server

/** What the probe keeps per TCP loop: lag samples and CPU numbers, written on the loop thread only. */
private class LoopProbe(
    val index: Int,
    val loop: ChannelLoop,
) {
    @Volatile var threadName = "?"

    @Volatile var threadId = -1L
    val lag = LongArray(400_000)
    val count = AtomicInteger(0)
    val cpus = IntArray(1024)
    val scratch = Native.scratch()

    fun record(lagNs: Long) {
        val i = count.get()
        if (i < lag.size) {
            lag[i] = lagNs
            count.lazySet(i + 1)
        }
        val c = Native.cpu(scratch)
        if (c in cpus.indices) cpus[c]++
    }

    fun reset() {
        count.set(0)
        cpus.fill(0)
    }
}

private class ProbeTask(
    private val probe: LoopProbe,
    private val submitted: Long,
) : LoopTask() {
    override fun run(loop: ChannelLoop) = probe.record(System.nanoTime() - submitted)

    override fun gone(end: LoopStopped) = Unit
}

private class SetupTask(
    private val probe: LoopProbe,
    private val qos: String?,
    private val done: CompletableDeferred<String>,
) : LoopTask() {
    override fun run(loop: ChannelLoop) {
        val t = Thread.currentThread()
        probe.threadName = t.name
        probe.threadId = t.threadId()
        val set = qos?.let { "qos=$it rc=${Native.setQos(it)}" } ?: "qos=unchanged"
        done.complete("${t.name} $set")
    }

    override fun gone(end: LoopStopped) {
        done.complete("stopped")
    }
}

private val threads = ManagementFactory.getThreadMXBean()
private val osBean = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean

private class ServerState {
    val probes = ArrayList<LoopProbe>()

    /** Connection index (from the hello frame) to loop thread name and class. */
    val placed = ConcurrentHashMap<Long, String>()
    var cpuBase = HashMap<Long, Long>()
    var wallBase = System.nanoTime()
    var processCpuBase = osBean.processCpuTime

    /** Rows "S tMs loopIndex busyPct lagP50us lagMaxUs" every [SERIES_MS], from the last RESET. */
    val series = java.util.concurrent.ConcurrentLinkedQueue<String>()

    @Volatile var seriesStart = System.nanoTime()

    fun reset() {
        probes.forEach { it.reset() }
        series.clear()
        seriesStart = System.nanoTime()
        cpuBase = threadCpus()
        wallBase = System.nanoTime()
        processCpuBase = osBean.processCpuTime
    }

    fun threadCpus(): HashMap<Long, Long> {
        val m = HashMap<Long, Long>()
        for (t in Thread.getAllStackTraces().keys) m[t.threadId()] = threads.getThreadCpuTime(t.threadId())
        return m
    }

    /** One line per loop-like thread: name, busy (CPU / wall, per cent), lag p50/p99/max us, connections placed, top CPUs. */
    fun stats(): String {
        val wall = System.nanoTime() - wallBase
        val now = threadCpus()
        val names = Thread.getAllStackTraces().keys.associate { it.threadId() to it.name }
        val sb = StringBuilder()
        val byLoopProbe = probes.associateBy { it.threadId }
        val groups = java.util.TreeMap<String, Long>()
        for ((id, cpu) in now) {
            val name = names[id] ?: continue
            val d = cpu - (cpuBase[id] ?: 0L)
            val probe = byLoopProbe[id]
            if (name.startsWith("io-loop") || name.contains("quic") || probe != null) {
                val heavy = placed.values.count { it == "$name H" }
                val light = placed.values.count { it == "$name L" }
                sb.append("LOOP\t$name\tbusy=%.1f%%".format(d * 100.0 / wall))
                sb.append("\theavy=$heavy\tlight=$light")
                if (probe != null) {
                    val n = probe.count.get().coerceAtMost(probe.lag.size)
                    val a = probe.lag.copyOf(n).also { it.sort() }
                    sb.append(
                        "\tlagN=$n\tlagP50us=%.1f\tlagP99us=%.1f\tlagMaxUs=%.1f".format(
                            pctl(a, 0.5) / 1000.0,
                            pctl(a, 0.99) / 1000.0,
                            (a.lastOrNull() ?: 0L) / 1000.0,
                        ),
                    )
                    val top =
                        probe.cpus
                            .withIndex()
                            .filter { it.value > 0 }
                            .sortedByDescending { it.value }
                    sb.append("\tcpus=" + top.joinToString(",") { "${it.index}:${it.value}" })
                }
                sb.append('\n')
            } else {
                val kind =
                    when {
                        name.startsWith("DefaultDispatcher-worker") -> "dispatcher"
                        else -> "other"
                    }
                groups[kind] = (groups[kind] ?: 0L) + d
            }
        }
        for ((k, v) in groups) sb.append("GROUP\t$k\tcpu=%.1f%%\n".format(v * 100.0 / wall))
        sb.append("PROCESS\tcpu=%.1f%%\twallS=%.2f\n".format((osBean.processCpuTime - processCpuBase) * 100.0 / wall, wall / 1e9))
        sb.append("END\n")
        return sb.toString()
    }
}

private fun pctl(
    a: LongArray,
    p: Double,
): Double = if (a.isEmpty()) 0.0 else a[((a.size - 1) * p).toInt()].toDouble()

private fun control(
    host: String,
    port: Int,
    state: ServerState,
) {
    val ss = java.net.ServerSocket(port, 50, InetAddress.getByName(host))
    thread(isDaemon = true, name = "probe-ctl") {
        while (true) {
            val s = ss.accept()
            thread(isDaemon = true, name = "probe-ctl-conn") {
                s.use {
                    val r = it.getInputStream().bufferedReader()
                    val w = it.getOutputStream().bufferedWriter()
                    while (true) {
                        val line = r.readLine() ?: break
                        when (line) {
                            "CPU" -> w.write("${osBean.processCpuTime}\n")
                            "RESET" -> {
                                state.reset()
                                w.write("OK\n")
                            }
                            "STATS" -> w.write(state.stats())
                            "SERIES" -> {
                                for (row in state.series) w.write(row + "\n")
                                w.write("END\n")
                            }
                            else -> w.write("?\n")
                        }
                        w.flush()
                    }
                }
            }
        }
    }
}

private fun tcpServer(
    host: String,
    port: Int,
) = runBlocking<Unit> {
    val state = ServerState()
    control(host, port, state)
    // Take every loop of the shared group once, in index order: the round-robin cursor comes back to where it was.
    val group = ChannelLoopGroup.shared
    val qos = System.getProperty("probe.loopQos")
    repeat(group.size) { i ->
        val probe = LoopProbe(i, group.next())
        val done = CompletableDeferred<String>()
        probe.loop.submit(SetupTask(probe, qos, done))
        println("# loop $i ${done.await()}")
        state.probes += probe
    }
    println("# cpus=${Runtime.getRuntime().availableProcessors()} loops=${group.size}")
    if (System.getProperty("probe.lag") == "true") {
        thread(isDaemon = true, name = "probe-lag") {
            while (true) {
                for (p in state.probes) p.loop.submit(ProbeTask(p, System.nanoTime()))
                LockSupport.parkNanos(1_000_000)
            }
        }
        thread(isDaemon = true, name = "probe-series") {
            val lastCpu = LongArray(state.probes.size)
            val lastCount = IntArray(state.probes.size)
            var lastAt = System.nanoTime()
            var lastStart = state.seriesStart
            while (true) {
                LockSupport.parkNanos(SERIES_MS * 1_000_000L)
                val now = System.nanoTime()
                if (state.seriesStart != lastStart) {
                    lastStart = state.seriesStart
                    lastCount.fill(0)
                }
                for ((i, p) in state.probes.withIndex()) {
                    val cpu = threads.getThreadCpuTime(p.threadId)
                    val n = p.count.get().coerceAtMost(p.lag.size)
                    val from = lastCount[i].coerceAtMost(n)
                    val slice = p.lag.copyOfRange(from, n).also { it.sort() }
                    state.series +=
                        "S\t%d\t%d\t%.1f\t%.1f\t%.1f".format(
                            (now - state.seriesStart) / 1_000_000,
                            i,
                            (cpu - lastCpu[i]) * 100.0 / (now - lastAt),
                            pctl(slice, 0.5) / 1000.0,
                            (slice.lastOrNull() ?: 0L) / 1000.0,
                        )
                    lastCpu[i] = cpu
                    lastCount[i] = n
                }
                lastAt = now
            }
        }
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val echo = TcpListener.bind(port + 1, host = host).orReturn { error("echo bind: $it") }
    scope.launch {
        echo.serve {
            val peer = this
            val ended = CompletableDeferred<Unit>()
            val codec = FrameViewCodec()
            var mapped = false
            peer.receiveFrames(
                codec,
                handler =
                    object : TcpFrameHandler<Frame> {
                        override suspend fun onFrame(
                            value: Frame,
                            reply: com.ditchoom.transport.TcpReply,
                        ) {
                            if (!mapped) {
                                mapped = true
                                val heavy = value.seq and HEAVY_BIT != 0L
                                state.placed[value.seq and (HEAVY_BIT - 1)] = Thread.currentThread().name + if (heavy) " H" else " L"
                            }
                            reply.trySend(value, codec)
                        }

                        override fun onEnd(end: End) {
                            ended.complete(Unit)
                        }
                    },
            )
            ended.await()
            peer.close()
        }
    }
    println("READY")
    System.out.flush()
    awaitCancellation()
}

private fun quicServer(
    host: String,
    port: Int,
) = runBlocking<Unit>(Dispatchers.IO) {
    val state = ServerState()
    control(host, port, state)
    println("# cpus=${Runtime.getRuntime().availableProcessors()} tcpLoops=${ChannelLoopGroup.defaultSize()} (quic server: one loop)")
    QuicListener
        .bind(Quiche, port + 1, QuicLoopback.ALPN, loopbackTls(), QuicLoopback.OPTIONS, host) {
            val listener = this
            launch { listener.serve { handleStreams { sinkOrEchoForLoad(this) } } }
            println("READY")
            System.out.flush()
            kotlinx.coroutines.delay(Long.MAX_VALUE)
        }.getOrElse { error("quic server: $it") }
}

// ---------------------------------------------------------------------------------------------------------------- client

private class Ctl(
    host: String,
    port: Int,
) : AutoCloseable {
    private val s = java.net.Socket(InetAddress.getByName(host), port)
    private val r = s.getInputStream().bufferedReader()
    private val w = s.getOutputStream().bufferedWriter()

    fun ask(cmd: String): String {
        w.write("$cmd\n")
        w.flush()
        if (cmd != "STATS" && cmd != "SERIES") return r.readLine()
        val sb = StringBuilder()
        while (true) {
            val line = r.readLine() ?: break
            if (line == "END") break
            sb.append(line).append('\n')
        }
        return sb.toString()
    }

    override fun close() = s.close()
}

/** Which of [heavy] + [light] connection slots, in connect order, carry the heavy ones. */
private fun heavySlots(
    heavy: Int,
    light: Int,
    order: String,
    loops: Int,
): Set<Int> {
    val total = heavy + light
    return when {
        // Connection k lands on loop (k + 1) % loops (the listener took the slot before): every heavy one on one loop.
        order == "aligned" -> (0 until heavy).map { it * loops }.toSet()
        order == "spread" -> (0 until heavy).map { it }.toSet()
        order.startsWith("random:") -> {
            val rnd = java.util.Random(order.removePrefix("random:").toLong())
            (0 until total).shuffled(rnd).take(heavy).toSet()
        }
        else -> error("order $order")
    }.also { require(it.all { k -> k < total }) { "slots $it outside $total connections" } }
}

private fun tcpMix(
    host: String,
    port: Int,
    heavy: Int,
    light: Int,
    seconds: Int,
    order: String,
) {
    val loops = Integer.getInteger("probe.serverLoops", 4)
    val slots = heavySlots(heavy, light, order, loops)
    val total = heavy + light
    val codec = FrameCodec()
    val stop = CompletableDeferred<Unit>()
    val measuring =
        java.util.concurrent.atomic
            .AtomicBoolean(false)
    val heavyFrames =
        java.util.concurrent.atomic
            .AtomicLongArray(total)
    val lightLat = Array(total) { LongArray(200_000) }
    val lightCount = IntArray(total)
    val ready = Array(total) { CompletableDeferred<Unit>() }
    val workers = ArrayList<Thread>()
    for (k in 0 until total) {
        val isHeavy = k in slots
        if (k > 0) runBlocking { ready[k - 1].await() }
        workers +=
            thread(name = "mix-$k", isDaemon = true) {
                runBlocking {
                    val c = TcpConnection.connect(host, port + 1).orReturn { error("connect $k: $it") }
                    val hello = Frame(k.toLong() or if (isHeavy) HEAVY_BIT else 0L)
                    c.write(hello, codec).fold({ }, { error("hello $k: $it") })
                    c.read(codec) { f: Frame -> f.seq }.fold({ }, { error("hello echo $k: $it") })
                    ready[k].complete(Unit)
                    val f = Frame(1)
                    if (isHeavy) {
                        while (!stop.isCompleted) {
                            repeat(PIPELINE) { c.write(f, codec).fold({ }, { error("send: $it") }) }
                            repeat(PIPELINE) { c.read(codec) { e: Frame -> e.seq }.fold({ }, { error("read: $it") }) }
                            if (measuring.get()) heavyFrames.addAndGet(k, PIPELINE.toLong())
                        }
                    } else {
                        while (!stop.isCompleted) {
                            val t = System.nanoTime()
                            c.write(f, codec).fold({ }, { error("send: $it") })
                            c.read(codec) { e: Frame -> e.seq }.fold({ }, { error("read: $it") })
                            val dt = System.nanoTime() - t
                            if (measuring.get() && lightCount[k] < lightLat[k].size) lightLat[k][lightCount[k]++] = dt
                            LockSupport.parkNanos(LIGHT_INTERVAL_NS)
                        }
                    }
                    c.close()
                }
            }
    }
    runBlocking { ready[total - 1].await() }
    Ctl(host, port).use { ctl ->
        Thread.sleep(3_000)
        ctl.ask("RESET")
        measuring.set(true)
        val t0 = System.nanoTime()
        Thread.sleep(seconds * 1000L)
        measuring.set(false)
        val wall = (System.nanoTime() - t0) / 1e9
        val stats = ctl.ask("STATS")
        stop.complete(Unit)
        println("# order=$order heavy=$heavy light=$light slots=${slots.sorted()} serverLoops=$loops seconds=$seconds")
        print(stats)
        // Light latency by the loop each light connection sits on: (k + 1) % loops.
        val byLoop = java.util.TreeMap<Int, MutableList<Long>>()
        for (k in 0 until total) {
            if (k in slots) continue
            val list = byLoop.getOrPut((k + 1) % loops) { ArrayList() }
            for (i in 0 until lightCount[k]) list += lightLat[k][i]
        }
        val heavyOn = IntArray(loops)
        for (k in slots) heavyOn[(k + 1) % loops]++
        for ((loop, list) in byLoop) {
            val a = list.toLongArray().also { it.sort() }
            println(
                "LIGHT\tloopIndex=$loop\theavyHere=${heavyOn[loop]}\tn=${a.size}\tp50us=%.1f\tp99us=%.1f\tp999us=%.1f".format(
                    pctl(a, 0.5) / 1000.0,
                    pctl(a, 0.99) / 1000.0,
                    pctl(a, 0.999) / 1000.0,
                ),
            )
        }
        val all =
            byLoop.values
                .flatten()
                .toLongArray()
                .also { it.sort() }
        println(
            "LIGHT\tall\tn=${all.size}\tp50us=%.1f\tp99us=%.1f\tp999us=%.1f".format(
                pctl(all, 0.5) / 1000.0,
                pctl(all, 0.99) / 1000.0,
                pctl(all, 0.999) / 1000.0,
            ),
        )
        var sum = 0L
        for (k in slots.sorted()) {
            val v = heavyFrames.get(k)
            sum += v
            println("HEAVY\tconn=$k\tloopIndex=${(k + 1) % loops}\tframesPerS=%.0f".format(v / wall))
        }
        println("HEAVY\tall\tframesPerS=%.0f".format(sum / wall))
    }
    Runtime.getRuntime().halt(0)
}

private val PIPELINE: Int = Integer.getInteger("probe.pipeline", 16)
private val LIGHT_INTERVAL_NS: Long = java.lang.Long.getLong("probe.lightIntervalNs", 1_000_000L)

private fun tcpEcho(
    host: String,
    port: Int,
    warm: Int,
    trips: Int,
) = runBlocking {
    val codec = FrameCodec()
    val c = TcpConnection.connect(host, port + 1).orReturn { error("connect: $it") }
    val f = Frame(0)
    c.write(f, codec).fold({ }, { error("hello: $it") })
    c.read(codec) { e: Frame -> e.seq }.fold({ }, { error("hello echo: $it") })

    suspend fun trip() {
        c.write(f, codec).fold({ }, { error("send: $it") })
        c.read(codec) { e: Frame -> e.seq }.fold({ }, { error("read: $it") })
    }
    repeat(warm) { trip() }
    Ctl(host, port).use { ctl ->
        ctl.ask("RESET")
        val s0 = ctl.ask("CPU").toLong()
        val lat = LongArray(trips)
        for (i in 0 until trips) {
            val t = System.nanoTime()
            trip()
            lat[i] = System.nanoTime() - t
        }
        val s1 = ctl.ask("CPU").toLong()
        val stats = ctl.ask("STATS")
        lat.sort()
        println(
            "R\ttcp-echo\tp50us=%.1f\tp99us=%.1f\tcpuServerUsPerOp=%.2f".format(
                pctl(lat, 0.5) / 1000.0,
                pctl(lat, 0.99) / 1000.0,
                (s1 - s0) / 1000.0 / trips,
            ),
        )
        print(stats)
    }
    Runtime.getRuntime().halt(0)
}

private fun quicBulk(
    host: String,
    port: Int,
    conns: Int,
    seconds: Int,
) {
    assertQuicheBackend()
    val stop = CompletableDeferred<Unit>()
    val measuring =
        java.util.concurrent.atomic
            .AtomicBoolean(false)
    val bytes =
        java.util.concurrent.atomic
            .AtomicLong(0)
    val connected = AtomicInteger(0)
    repeat(conns) { i ->
        thread(name = "bulk-$i", isDaemon = true) {
            runBlocking(Dispatchers.IO) {
                QuicConnection
                    .connect(
                        Quiche,
                        host,
                        port + 1,
                        QuicLoopback.ALPN,
                        QuicLoopback.OPTIONS,
                        TransportConfig.Default.withConnectTimeout(IO_TIMEOUT),
                    ) {
                        val scope = this
                        connected.incrementAndGet()
                        val chunk = scope.bufferFactory.allocate(CHUNK.bytes)
                        repeat(CHUNK) { chunk.writeByte('D'.code.toByte()) }
                        while (!stop.isCompleted) {
                            scope
                                .openStream {
                                    repeat(BULK_BYTES / CHUNK) {
                                        chunk.position(0)
                                        chunk.setLimit(CHUNK)
                                        send.writeBounded(chunk)
                                    }
                                    send.finish()
                                    receive.readToEnd()
                                }.getOrElse { error("no stream was opened: $it") }
                            if (measuring.get()) bytes.addAndGet(BULK_BYTES.toLong())
                        }
                        chunk.freeIfNeeded()
                    }.getOrElse { error("connect $i: $it") }
            }
        }
    }
    while (connected.get() < conns) Thread.sleep(10)
    Ctl(host, port).use { ctl ->
        Thread.sleep(3_000)
        ctl.ask("RESET")
        val s0 = ctl.ask("CPU").toLong()
        val c0 = osBean.processCpuTime
        measuring.set(true)
        val t0 = System.nanoTime()
        Thread.sleep(seconds * 1000L)
        measuring.set(false)
        val wall = (System.nanoTime() - t0) / 1e9
        val s1 = ctl.ask("CPU").toLong()
        val c1 = osBean.processCpuTime
        val stats = ctl.ask("STATS")
        val mib = bytes.get() / 1048576.0
        println(
            "R\tquic-bulk\tconns=$conns\tMiBps=%.1f\tserverCpuCores=%.2f\tserverMsPerMiB=%.2f\tclientCpuCores=%.2f".format(
                mib / wall,
                (s1 - s0) / 1e9 / wall,
                (s1 - s0) / 1e6 / mib,
                (c1 - c0) / 1e9 / wall,
            ),
        )
        print(stats)
    }
    stop.complete(Unit)
    Runtime.getRuntime().halt(0)
}

private val HOT: Int = Integer.getInteger("probe.hot", 4)

private val SERIES_MS: Long = java.lang.Long.getLong("probe.seriesMs", 20L)

/**
 * Loads that change over time, 64 connections on 4 server loops (connection k on loop (k + 1) % 4):
 *  burst:B   4 connections on loop 1 burst at full speed for B ms every second; the rest light
 *  wave:P    4 hot connections, all on one loop, that loop changes every P ms (a different 4 connections each time)
 *  rise:T    every connection light; at T ms the 4 on loop 1 turn heavy and stay heavy
 *  short:N   32 light connections; every 2 s a wave of N short connections (connect, 64 frames, close) arrives at once
 */
private fun tcpScenario(
    host: String,
    port: Int,
    scenario: String,
    seconds: Int,
) {
    val loops = Integer.getInteger("probe.serverLoops", 4)
    val kind = scenario.substringBefore(':')
    val arg = scenario.substringAfter(':').toLong()
    val total = if (kind == "short") 32 else 64
    val codec = FrameCodec()
    val stop = CompletableDeferred<Unit>()
    val ready = Array(total) { CompletableDeferred<Unit>() }
    val t0 =
        java.util.concurrent.atomic
            .AtomicLong(Long.MAX_VALUE)

    fun hot(
        k: Int,
        tMs: Long,
    ): Boolean {
        val loop = (k + 1) % loops
        return when (kind) {
            "burst" -> loop == 1 && k < HOT * loops && tMs >= 0 && tMs % 1000 < arg
            "wave" -> {
                if (tMs < 0) return false
                val phase = (tMs / arg).toInt()
                val hotLoop = phase % loops
                val round = (phase / loops) % (total / (HOT * loops)).coerceAtLeast(1)
                loop == hotLoop && (k / loops) in (round * HOT) until (round * HOT + HOT)
            }
            "rise" -> loop == 1 && k < HOT * loops && tMs >= arg
            else -> false
        }
    }
    for (k in 0 until total) {
        if (k > 0) runBlocking { ready[k - 1].await() }
        thread(name = "sc-$k", isDaemon = true) {
            runBlocking {
                val c = TcpConnection.connect(host, port + 1).orReturn { error("connect $k: $it") }
                c.write(Frame(k.toLong()), codec).fold({ }, { error("hello $k: $it") })
                c.read(codec) { f: Frame -> f.seq }.fold({ }, { error("hello echo $k: $it") })
                ready[k].complete(Unit)
                val f = Frame(1)
                while (!stop.isCompleted) {
                    val tMs = (System.nanoTime() - t0.get()) / 1_000_000
                    if (hot(k, tMs)) {
                        repeat(PIPELINE) { c.write(f, codec).fold({ }, { error("send: $it") }) }
                        repeat(PIPELINE) { c.read(codec) { e: Frame -> e.seq }.fold({ }, { error("read: $it") }) }
                    } else {
                        c.write(f, codec).fold({ }, { error("send: $it") })
                        c.read(codec) { e: Frame -> e.seq }.fold({ }, { error("read: $it") })
                        LockSupport.parkNanos(LIGHT_INTERVAL_NS)
                    }
                }
                c.close()
            }
        }
    }
    runBlocking { ready[total - 1].await() }
    if (kind == "short") {
        thread(name = "sc-waves", isDaemon = true) {
            runBlocking(Dispatchers.IO) {
                while (!stop.isCompleted) {
                    val now = System.nanoTime()
                    if (now >= t0.get()) {
                        val wave =
                            List(arg.toInt()) {
                                launch {
                                    val c = TcpConnection.connect(host, port + 1).orReturn { return@launch }
                                    val f = Frame(1_000_000)
                                    c.write(f, codec).fold({ }, { })
                                    c.read(codec) { e: Frame -> e.seq }.fold({ }, { })
                                    repeat(64) {
                                        c.write(f, codec).fold({ }, { })
                                        c.read(codec) { e: Frame -> e.seq }.fold({ }, { })
                                    }
                                    c.close()
                                }
                            }
                        wave.forEach { it.join() }
                    }
                    kotlinx.coroutines.delay(2_000)
                }
            }
        }
    }
    Ctl(host, port).use { ctl ->
        Thread.sleep(2_000)
        ctl.ask("RESET")
        t0.set(System.nanoTime())
        Thread.sleep(seconds * 1000L)
        val series = ctl.ask("SERIES")
        stop.complete(Unit)
        println("# scenario=$scenario seconds=$seconds serverLoops=$loops seriesMs=$SERIES_MS")
        print(series)
    }
    Runtime.getRuntime().halt(0)
}

fun main(args: Array<String>) {
    val role = args[0]
    val mode = args[1]
    val host = args[2]
    val port = args[3].toInt()
    if (role == "server") {
        when (mode) {
            "tcp" -> tcpServer(host, port)
            "quic" -> quicServer(host, port)
            else -> error("mode $mode")
        }
    } else {
        println("# client mode=$mode cpus=${Runtime.getRuntime().availableProcessors()} jdk=${System.getProperty("java.version")}")
        when (mode) {
            "tcp-scenario" -> tcpScenario(host, port, args[4], args[5].toInt())
            "tcp-mix" -> tcpMix(host, port, args[4].toInt(), args[5].toInt(), args[6].toInt(), args[7])
            "tcp-echo" -> tcpEcho(host, port, args[4].toInt(), args[5].toInt())
            "quic-bulk" -> quicBulk(host, port, args[4].toInt(), args[5].toInt())
            else -> error("mode $mode")
        }
    }
}
