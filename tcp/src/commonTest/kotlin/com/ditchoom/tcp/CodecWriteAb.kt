@file:OptIn(
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.io.chunk.EarlyRuns
import com.ditchoom.io.chunk.SendBudget
import com.ditchoom.io.chunk.WriteCounting
import com.ditchoom.io.flush
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicInt
import kotlin.test.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Old against new on every platform and over a real wire: `old` encodes into a buffer the caller owns and [send]s it (what a
 * user does today); `new` is `write(value, codec)` with one `flush` a burst, `first` the same with the first run that fills leaving at
 * once (the tail at the end of the turn). A variant may name its budget: `new@128/32` is 128 KiB high, 32 KiB low.
 *
 * Opt-in by the environment (`SOCKET_AB=1`), so a normal run skips it. Knobs: `SOCKET_AB_VARIANTS` (default `old,new,first`),
 * `SOCKET_AB_CELLS` (`64x1,64x100,64x1000,512x1,512x100,512x1000`: size x burst), `SOCKET_AB_ROUNDS` (5),
 * `SOCKET_AB_MESSAGES` (200000 a cell), `SOCKET_AB_ROLE`: `local` (the default: a server on this host's loopback),
 * `server` (serves the acks until `SOCKET_AB_SECS`, on `SOCKET_AB_BIND` + `SOCKET_AB_PORT`) or `client` (dials
 * `SOCKET_AB_HOST`:`SOCKET_AB_PORT`).
 *
 * The peer is a sink that acknowledges with one byte when a burst's first message has arrived and one when the burst has;
 * the writer's burst runs on one single-threaded dispatcher (the writer's turn). Rows: messages a second, OS calls a burst
 * (the acks the peer sends from this process, locally, are taken out), CPU microseconds a message (whole process, so a
 * local row includes the peer), first-message round trip (first byte to its ack) p50/p99, and the runs the link allocated.
 * Lines start `AB\t`.
 */
class CodecWriteAb {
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
            val pattern = (value.toLong() shl 32) or (value.toLong() and 0xFFFFFFFFL)
            // Eight bytes a call: a byte a call would measure the buffer's per-call cost, which is not what is compared here.
            repeat((size - 4) / 8) { buffer.writeLong(pattern) }
            repeat((size - 4) % 8) { buffer.writeByte(value.toByte()) }
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int = buffer.readInt().also { buffer.position(buffer.position() + size - 4) }
    }

    /** The default factory counting the allocations of one run's size: what a link's pending runs cost in memory. */
    private class RunCounting(
        private val runBytes: Int,
    ) : BufferFactory by BufferFactory.Default {
        val runs = AtomicInt(0)

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            if (size.inWholeBytes == runBytes.toLong()) runs.addAndFetch(1)
            return BufferFactory.Default.allocate(size, byteOrder)
        }
    }

    private class Variant(
        val name: String,
        val mode: String,
        val high: Int,
        val low: Int,
    ) {
        lateinit var link: TcpConnection
        val factory = RunCounting(SendBudget.RUN_BYTES)

        fun config(): TcpConfig {
            val base =
                TransportConfig.Default
                    .leaked()
                    .withBufferFactory(factory)
            val transport =
                if (mode == "old") {
                    base
                } else {
                    base.withSendBudget(SendBudget(high, low, early = if (mode == "first") EarlyRuns.FirstRun else EarlyRuns.Never))
                }
            return TcpConfig.client(transport, options = TcpOptions.Default.withNoDelay())
        }
    }

    private class Row(
        val variant: String,
        val size: Int,
        val burst: Int,
        val messagesPerSecond: Double,
        val osCallsPerBurst: Double,
        val cpuMicrosPerMessage: Double,
        val firstP50Micros: Double,
        val firstP99Micros: Double,
        val runsAllocated: Int,
    )

    private fun variants(spec: String): List<Variant> =
        spec.split(',').map {
            val (mode, budget) = if ('@' in it) it.substringBefore('@') to it.substringAfter('@') else it to ""
            val high = budget.substringBefore('/', "256").toInt() * 1024
            val low = budget.substringAfter('/', "64").toInt() * 1024
            Variant(it, mode, high, low)
        }

    @Test
    fun measure() {
        if (abEnv("SOCKET_AB") == null) return
        runTestNoTimeSkipping(timeout = 90.minutes) { run() }
    }

    private suspend fun run() {
        val role = abEnv("SOCKET_AB_ROLE") ?: "local"
        val port = abEnv("SOCKET_AB_PORT")?.toInt() ?: -1
        if (role == "server") {
            serve(abEnv("SOCKET_AB_BIND") ?: "127.0.0.1", port, (abEnv("SOCKET_AB_SECS") ?: "1800").toInt())
            return
        }
        val variants = variants(abEnv("SOCKET_AB_VARIANTS") ?: "old,new,first")
        val cells =
            (abEnv("SOCKET_AB_CELLS") ?: "64x1,64x100,64x1000,512x1,512x100,512x1000").split(',').map {
                it.substringBefore('x').toInt() to it.substringAfter('x').toInt()
            }
        val rounds = (abEnv("SOCKET_AB_ROUNDS") ?: "5").toInt()
        val total = (abEnv("SOCKET_AB_MESSAGES") ?: "200000").toInt()
        val localAcks = AtomicInt(0)
        val scope = CoroutineScope(Dispatchers.Default)
        val dialPort: Int
        var closeServer: (suspend () -> Unit)? = null
        val host: String
        if (role == "client") {
            host = abEnv("SOCKET_AB_HOST") ?: error("SOCKET_AB_HOST")
            dialPort = port
        } else {
            host = "127.0.0.1"
            val server =
                PlatformTcpListener.allocate(
                    TcpConfig.server(TransportConfig.Default.leaked(), options = TcpOptions.Default.withNoDelay()),
                )
            val flow = server.bind(BindTo.at(IpAddress(host), LocalPort.Ephemeral))
            dialPort = server.port().number
            scope.launch { flow.collect { peer -> scope.launch { servePeer(peer, localAcks) } } }
            closeServer = { server.close() }
        }
        WriteCounting.enable()
        val rows = mutableListOf<Row>()
        val writer = Dispatchers.Default.limitedParallelism(1)
        try {
            val acks = HashMap<Variant, Channel<TimeSource.Monotonic.ValueTimeMark>>()
            for (v in variants) {
                v.link = TcpConnection.allocate(v.config()).also { it.open(Dial(host, dialPort)) }
                val channel = Channel<TimeSource.Monotonic.ValueTimeMark>(Channel.UNLIMITED)
                acks[v] = channel
                scope.launch {
                    // One byte an ack: the time each one was read.
                    // Ends with the link: the close at the end of the run is not a failure of the run.
                    runCatching {
                        while (true) {
                            val bytes = v.link.readBuffer(Duration.INFINITE)
                            repeat(bytes.remaining()) { channel.trySend(TimeSource.Monotonic.markNow()) }
                        }
                    }
                }
            }
            val warm = cells.last()
            repeat(2) { for (v in variants) cell(v, acks.getValue(v), writer, warm.first, warm.second, total / 5, localAcks) }
            for (round in 0 until rounds) {
                for ((size, burst) in cells) {
                    val order = if (round % 2 == 0) variants else variants.reversed()
                    for (v in order) {
                        rows.add(cell(v, acks.getValue(v), writer, size, burst, total, localAcks))
                    }
                }
            }
        } finally {
            for (v in variants) runCatching { v.link.close() }
            closeServer?.invoke()
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
        println("AB\tvariant\tsize\tburst\tmsgs_per_s\tos_calls_per_burst\tcpu_us_per_msg\tfirst_p50_us\tfirst_p99_us\truns_allocated")
        for (key in rows
            .map {
                Triple(it.size, it.burst, it.variant)
            }.distinct()
            .sortedWith(compareBy({ it.first }, { it.second }, { it.third }))) {
            val g = rows.filter { it.size == key.first && it.burst == key.second && it.variant == key.third }

            fun med(f: (Row) -> Double) = g.map(f).sorted()[g.size / 2]
            println(
                "AB\t${key.third}\t${key.first}\t${key.second}\t${fmt(
                    med { it.messagesPerSecond },
                    0,
                )}\t${fmt(med { it.osCallsPerBurst }, 2)}\t" +
                    "${fmt(
                        med { it.cpuMicrosPerMessage },
                        3,
                    )}\t${fmt(med { it.firstP50Micros }, 1)}\t${fmt(med { it.firstP99Micros }, 1)}\t${g.maxOf { it.runsAllocated }}",
            )
        }
    }

    private fun fmt(
        value: Double,
        digits: Int,
    ): String {
        var scale = 1L
        repeat(digits) { scale *= 10 }
        val scaled = kotlin.math.round(value * scale).toLong()
        if (digits == 0) return scaled.toString()
        val whole = scaled / scale
        val frac = (scaled % scale).toString().padStart(digits, '0')
        return "$whole.$frac"
    }

    private fun osCalls(): Long = WriteCounting.snapshots().values.sumOf { it.osCalls }

    private suspend fun cell(
        v: Variant,
        acks: Channel<TimeSource.Monotonic.ValueTimeMark>,
        writer: kotlinx.coroutines.CoroutineDispatcher,
        size: Int,
        burst: Int,
        total: Int,
        localAcks: AtomicInt,
    ): Row {
        println("AB\t# ${v.name} ${size}x$burst")
        val codec = Message(size)
        val bursts = (total / burst).coerceAtLeast(20)
        val firsts = LongArray(bursts)
        val scratch = BufferFactory.Default.allocate(size.bytes)
        val header = BufferFactory.Default.allocate(16.bytes)
        header.writeInt(bursts)
        header.writeInt(burst * size)
        header.writeInt(if (burst == 1) -1 else size)
        header.writeInt(MAGIC)
        header.resetForRead()
        v.link.write(header).fold({ }, { error("header: $it") })
        val acksBefore = localAcks.load()
        val calls0 = osCalls()
        val cpu0 = abProcessCpuNanos()
        val start = TimeSource.Monotonic.markNow()
        withContext(writer) {
            for (b in 0 until bursts) {
                val t0 = TimeSource.Monotonic.markNow()
                if (v.mode == "old") {
                    for (i in 0 until burst) {
                        scratch.resetForWrite()
                        codec.encode(scratch, i, EncodeContext.Empty)
                        scratch.resetForRead()
                        v.link.write(scratch).fold({ }, { error("$it") })
                    }
                } else {
                    for (i in 0 until burst) v.link.write(i, codec).fold({ }, { error("$it") })
                    v.link.flush().fold({ }, { error("$it") })
                }
                val first = if (burst == 1) null else acks.receive()
                val done = acks.receive()
                firsts[b] = ((first ?: done) - t0).inWholeNanoseconds
            }
        }
        val wall = start.elapsedNow().inWholeNanoseconds / 1e9
        val cpu = (abProcessCpuNanos() - cpu0) / 1e3
        val messages = bursts.toLong() * burst
        val acksSent = localAcks.load() - acksBefore
        firsts.sort()
        return Row(
            v.name,
            size,
            burst,
            messages / wall,
            ((osCalls() - calls0) - acksSent).toDouble() / bursts,
            if (cpu < 0) -1.0 else cpu / messages,
            firsts[bursts / 2] / 1e3,
            firsts[(bursts * 99 / 100).coerceAtMost(bursts - 1)] / 1e3,
            v.factory.runs.load(),
        )
    }

    /** The sink on [peer] until it or the run ends; the accepted socket is closed either way, so the run leaves no socket open. */
    private suspend fun servePeer(
        peer: TcpConnection,
        acksSent: AtomicInt?,
    ) {
        try {
            runCatching { sink(peer, acksSent) }
        } finally {
            withContext(NonCancellable) { runCatching { peer.close() } }
        }
    }

    /** The acknowledging sink of one connection: a header (bursts, burst bytes, first bytes, magic), then the bursts. */
    private suspend fun sink(
        peer: TcpConnection,
        acksSent: AtomicInt?,
    ) {
        val header = IntArray(4)
        var headerAt = 0
        var burstsLeft = 0
        var burstBytes = 0
        var firstBytes = 0
        var inBurst = 0
        var headerByteIndex = 0
        val ack = BufferFactory.Default.allocate(1.bytes)

        suspend fun send(kind: Byte) {
            ack.resetForWrite()
            ack.writeByte(kind)
            ack.resetForRead()
            peer.write(ack).fold({ }, { error("ack: $it") })
            acksSent?.addAndFetch(1)
        }
        while (true) {
            val bytes = peer.readBuffer(Duration.INFINITE)
            while (bytes.hasRemaining()) {
                if (burstsLeft == 0) {
                    // header bytes, big endian ints
                    val b = bytes.readByte().toInt() and 0xFF
                    header[headerAt] = (header[headerAt] shl 8) or b
                    if (++headerByteIndex % 4 == 0) headerAt++
                    if (headerAt == 4) {
                        check(header[3] == MAGIC) { "framing lost" }
                        burstsLeft = header[0]
                        burstBytes = header[1]
                        firstBytes = header[2]
                        inBurst = 0
                        headerAt = 0
                        headerByteIndex = 0
                        header.fill(0)
                    }
                } else {
                    val take = minOf(bytes.remaining(), burstBytes - inBurst)
                    val before = inBurst
                    bytes.position(bytes.position() + take)
                    inBurst += take
                    if (firstBytes > 0 && before < firstBytes && inBurst >= firstBytes) send('F'.code.toByte())
                    if (inBurst == burstBytes) {
                        send('D'.code.toByte())
                        inBurst = 0
                        burstsLeft--
                    }
                }
            }
        }
    }

    /** A server for a client on another host: serves every connection until [seconds] pass. */
    private suspend fun serve(
        bind: String,
        port: Int,
        seconds: Int,
    ) {
        val scope = CoroutineScope(Dispatchers.Default)
        val server =
            PlatformTcpListener.allocate(
                TcpConfig.server(TransportConfig.Default.leaked(), options = TcpOptions.Default.withNoDelay()),
            )
        val flow = server.bind(BindTo.at(IpAddress(bind), if (port == 0) LocalPort.Ephemeral else LocalPort.At(Port(port))))
        println("AB\tserving ${server.port()}")
        scope.launch { flow.collect { peer -> scope.launch { servePeer(peer, null) } } }
        delay(seconds.seconds)
        server.close()
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    private companion object {
        const val MAGIC = 0x0A0B0C0D
    }
}
