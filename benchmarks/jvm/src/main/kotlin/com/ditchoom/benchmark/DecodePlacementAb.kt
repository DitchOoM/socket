@file:OptIn(InternalSocketApi::class, InternalIoApi::class, InternalQuicApi::class)

package com.ditchoom.benchmark

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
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
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.queue
import com.ditchoom.io.read
import com.ditchoom.outcome.End
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.receiveFrames
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpFrameHandler
import com.ditchoom.tcp.bindTcp
import com.ditchoom.tcp.connectTcp
import com.ditchoom.tcp.receiveFrames
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import java.lang.management.ManagementFactory
import java.net.InetAddress
import kotlin.concurrent.thread

/** What this file's connections and servers belong to: nothing ends it, each leaves it when it ends. */
private val tcpOwner = ConnectionScope(CoroutineScope(SupervisorJob()))

// The decode-placement A/B (docs/perf-log.md, 2026-12-14): a fixed-size 64-byte codec echoed over TCP and QUIC, with
//   tcp-recv   the server handler is a suspend receive(codec) loop (the old path decodes on the reader; the new one on the loop)
//   tcp-cb     (a build from before the one frame handler only) the quick TcpFrameCallback: reply.trySend in the loop's own pass
//   tcp-try    receiveFrames(ViewCodec) { value, reply -> reply.trySend(value, codec) }: the same shape through the one suspend handler
//   tcp-susp   receiveFrames(ViewCodec) { value, reply -> reply.send(value, codec) }: a suspend handler whose send is a tail call
//   tcp-direct a suspend handler whose last call is the direct-write send(maxBytes) { buffer -> ... }
//   tcp-susp-more   the same with code after the send (a state machine: one continuation a frame)
//   tcp-susp-yield  a suspend handler that really suspends (yield) on every frame: the slow path, reads stop, a worker goes on
//   quic-recv  the same over one QUIC stream
//   quic-cb    the server's frames arrive in receiveFrames(ViewCodec) { value, reply -> reply.trySend }, in the loop's own pass
// The client is the same suspend round trip for every arm. Server ports: P (control), P+1 (echo). The client prints
// "R arm cell p50us p99us cpuClientUsPerOp cpuServerUsPerOp" lines; CPU is the whole process's, JIT and GC included.
// Run it twice, once from a build of the commit before placement and once after, and interleave the runs.

/** The reply size of the `tcp-reply` arm, in bytes: `-Dab.reply=N` (a multiple of 4, at least 12). */
private val REPLY: Int = Integer.getInteger("ab.reply", 64)

/** The frame size in bytes: 64 unless `-Dab.frame=N` (a multiple of 4, at least 12). */
private val FRAME: Int = Integer.getInteger("ab.frame", 64)

/** [FRAME] bytes (64 by default): its length, a sequence number, then filler. The decoded value is what a handler would see. */
private class Ping(
    var seq: Long,
)

private open class PingCodec(
    private val size: Int = FRAME,
) : Codec<Ping>,
    FrameDetector {
    override val wireSize: WireSize = WireSize.exact(size.bytes)

    override fun encode(
        buffer: WriteBuffer,
        value: Ping,
        context: EncodeContext,
    ) {
        buffer.writeInt(size)
        buffer.writeLong(value.seq)
        repeat((size - 12) / 4) { buffer.writeInt(0) }
    }

    override fun wireSize(
        value: Ping,
        context: EncodeContext,
    ): WireSize = WireSize.exact(size.bytes)

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): Ping {
        buffer.readInt()
        val seq = buffer.readLong()
        buffer.position(buffer.position() + size - 12)
        return Ping(seq)
    }

    override fun frameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): FrameSize =
        if (stream.available() < baseOffset + 4) FrameSize.NeedsMoreData else FrameSize.declared(0, stream.peekInt(baseOffset).toLong())
}

/** The same frames decoded to one view the codec reuses, for the callback arm: borrowed for the callback, copied by nobody. */
private class PingViewCodec :
    PingCodec(),
    ViewCodec<Ping> {
    private val view = Ping(0)

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): Ping {
        buffer.readInt()
        view.seq = buffer.readLong()
        buffer.position(buffer.position() + FRAME - 12)
        return view
    }
}

private fun cpuNs(): Long = (ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean).processCpuTime

private fun controlServer(
    host: String,
    port: Int,
) {
    val ss = java.net.ServerSocket(port, 50, InetAddress.getByName(host))
    thread(isDaemon = true, name = "ctl") {
        while (true) {
            val s = ss.accept()
            thread(isDaemon = true) {
                s.use {
                    val r = it.getInputStream().bufferedReader()
                    val w = it.getOutputStream().bufferedWriter()
                    while (true) {
                        val line = r.readLine() ?: break
                        w.write(if (line == "CPU") "${cpuNs()}\n" else "?\n")
                        w.flush()
                    }
                }
            }
        }
    }
}

private fun ctl(
    host: String,
    port: Int,
): Long =
    java.net.Socket(InetAddress.getByName(host), port).use {
        it.getOutputStream().write("CPU\n".toByteArray())
        it.getOutputStream().flush()
        it
            .getInputStream()
            .bufferedReader()
            .readLine()
            .toLong()
    }

private fun pct(
    sorted: LongArray,
    p: Double,
): Double = sorted[minOf(sorted.size - 1, (sorted.size * p).toInt())] / 1000.0

fun main(args: Array<String>) {
    val role = args[0]
    val arm = args[1]
    val host = args[2]
    val port = args[3].toInt()
    if (role == "server") {
        controlServer(host, port)
        when (arm) {
            "tcp-recv" -> tcpServer(host, port + 1)
            "tcp-try", "tcp-susp", "tcp-direct", "tcp-susp-more", "tcp-susp-yield", "tcp-reply" -> tcpSuspendServer(host, port + 1, arm)
            "quic-recv" -> quicServer(host, port + 1, callback = false)
            "quic-cb" -> quicServer(host, port + 1, callback = true)
            else -> error("arm $arm")
        }
    } else {
        val warm = args[4].toInt()
        val trips = args[5].toInt()
        println("# arm=$arm host=$host jdk=${System.getProperty("java.version")} cpus=${Runtime.getRuntime().availableProcessors()}")
        when (arm) {
            "tcp-recv", "tcp-try", "tcp-susp", "tcp-direct", "tcp-susp-more", "tcp-susp-yield", "tcp-reply" ->
                tcpClient(
                    arm,
                    host,
                    port,
                    warm,
                    trips,
                )
            "quic-recv", "quic-cb" -> quicClient(arm, host, port, warm, trips)
            else -> error("arm $arm")
        }
    }
    System.out.flush()
    Runtime.getRuntime().halt(0)
}

private fun report(
    arm: String,
    lat: LongArray,
    cpuC: Long,
    cpuS: Long,
) {
    lat.sort()
    println(
        "R\t$arm\techo$FRAME\tp50us=${"%.1f".format(pct(lat, 0.5))}\tp99us=${"%.1f".format(pct(lat, 0.99))}" +
            "\tcpuClientUsPerOp=${"%.1f".format(cpuC / 1000.0 / lat.size)}\tcpuServerUsPerOp=${"%.1f".format(cpuS / 1000.0 / lat.size)}",
    )
}

private fun tcpServer(
    host: String,
    port: Int,
) = runBlocking<Unit> {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val echo = tcpOwner.bindTcp(BindTo.at(IpAddress(host), Port(port)), ServerTls.Plaintext).orReturn { error("echo bind: $it") }
    val codec = PingCodec()
    scope.launch {
        echo.serve {
            val peer = this
            try {
                while (true) {
                    val seq = peer.read(codec) { ping: Ping -> ping.seq }.fold({ it }, { return@serve })
                    peer.queue(Ping(seq), codec).fold({ }, { return@serve })
                }
            } catch (_: Exception) {
            } finally {
                peer.close(Shutdown.DEFAULT_WITHIN)
            }
        }
    }
    println("READY")
    System.out.flush()
    awaitCancellation()
}

/** The handler arms: the frames arrive in receiveFrames on the loop's thread, as [arm] says what the handler does. */
private fun tcpSuspendServer(
    host: String,
    port: Int,
    arm: String,
) = runBlocking<Unit> {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val echo = tcpOwner.bindTcp(BindTo.at(IpAddress(host), Port(port)), ServerTls.Plaintext).orReturn { error("echo bind: $it") }
    val viewCodec = PingViewCodec()
    var seen = 0L
    val handler: TcpFrameHandler<Ping> =
        when (arm) {
            "tcp-try" -> TcpFrameHandler { value, reply -> reply.trySend(value, viewCodec) }
            "tcp-susp" -> TcpFrameHandler { value, reply -> reply.send(value, viewCodec) }
            // The reply is REPLY bytes of the caller's own memory: copied into the queue below the copy limit, written from where it is above it.
            "tcp-reply" ->
                {
                    val out = BufferFactory.Default.allocate(REPLY.bytes)
                    PingCodec(REPLY).encode(out, Ping(1), EncodeContext.Empty)
                    out.resetForRead()
                    TcpFrameHandler { _, reply ->
                        out.position(0)
                        reply.send(out)
                    }
                }
            // Writes the frame itself, with nothing captured: no closure per frame (the client reads the sequence number but needs no echo of it).
            "tcp-direct" ->
                TcpFrameHandler { _, reply ->
                    reply.send(FRAME.bytes) { out ->
                        out.writeInt(FRAME)
                        out.writeLong(1L)
                        repeat((FRAME - 12) / 4) { out.writeInt(0) }
                    }
                }
            "tcp-susp-more" ->
                TcpFrameHandler { value, reply ->
                    reply.send(value, viewCodec)
                    seen++
                }
            else ->
                TcpFrameHandler { value, reply ->
                    yield()
                    reply.send(value, viewCodec)
                }
        }
    scope.launch {
        echo.serve {
            val peer = this
            val ended = CompletableDeferred<Unit>()
            peer.receiveFrames(
                viewCodec,
                handler =
                    object : TcpFrameHandler<Ping> by handler {
                        override fun onEnd(end: End) {
                            ended.complete(Unit)
                        }
                    },
            )
            ended.await()
            peer.close(Shutdown.DEFAULT_WITHIN)
        }
    }
    println("READY")
    System.out.flush()
    awaitCancellation()
}

private fun tcpClient(
    arm: String,
    host: String,
    port: Int,
    warm: Int,
    trips: Int,
) = runBlocking<Unit> {
    val codec = PingCodec()
    val answer = if (arm == "tcp-reply") PingCodec(REPLY) else codec
    val c = tcpOwner.connectTcp(Dial(host, port + 1), ClientTls.Plaintext).orReturn { error("connect: $it") }
    val ping = Ping(1)

    suspend fun trip() {
        c.queue(ping, codec).fold({ }, { error("send: $it") })
        c.read(answer) { echoed: Ping -> echoed.seq }.fold({ }, { error("echo ended: $it") })
    }
    repeat(warm) { trip() }
    val lat = LongArray(trips)
    val c0 = cpuNs()
    val s0 = ctl(host, port)
    for (i in 0 until trips) {
        val t = System.nanoTime()
        trip()
        lat[i] = System.nanoTime() - t
    }
    report(arm, lat, cpuNs() - c0, ctl(host, port) - s0)
    c.close(Shutdown.DEFAULT_WITHIN)
}

private fun quicServer(
    host: String,
    udpPort: Int,
    callback: Boolean,
) = runBlocking<Unit>(Dispatchers.IO) {
    val codec = PingCodec()
    val viewCodec = PingViewCodec()
    bindQuic(Quiche, BindTo.at(IpAddress(host), Port(udpPort)), QuicLoopback.ALPN, QuicLoopback.tlsConfig(), QuicLoopback.SERVER_OPTIONS) {
        val listener = this
        launch {
            listener.serve {
                acceptEachStream {
                    val stream = this as com.ditchoom.quic.QuicStream
                    if (callback) {
                        stream.receiveFrames(viewCodec) { ping: Ping, reply: QuicSendStream -> reply.trySend(ping, viewCodec) }
                        awaitCancellation()
                    } else {
                        while (true) {
                            val seq = stream.receive.read(codec) { ping: Ping -> ping.seq }.fold({ it }, { return@acceptEachStream })
                            stream.send.queue(Ping(seq), codec).fold({ }, { return@acceptEachStream })
                        }
                    }
                }
            }
        }
        println("READY")
        System.out.flush()
        kotlinx.coroutines.delay(Long.MAX_VALUE)
    }.getOrElse { error("quic server: $it") }
}

private fun quicClient(
    arm: String,
    host: String,
    port: Int,
    warm: Int,
    trips: Int,
) = runBlocking<Unit>(Dispatchers.IO) {
    assertQuicheBackend()
    val codec = PingCodec()
    connectQuic(
        Quiche,
        Dial(host, port + 1),
        QuicLoopback.ALPN,
        QuicLoopback.OPTIONS,
        TransportConfig.Default.withConnectTimeout(IO_TIMEOUT),
    ) {
        val conn = this
        val stream = conn.openBenchStream()
        val ping = Ping(1)

        suspend fun trip() {
            stream.send.queue(ping, codec).fold({ }, { error("send: $it") })
            stream.receive.read(codec) { echoed: Ping -> echoed.seq }.fold({ }, { error("echo ended: $it") })
        }
        repeat(warm) { trip() }
        val lat = LongArray(trips)
        val c0 = cpuNs()
        val s0 = ctl(host, port)
        for (i in 0 until trips) {
            val t = System.nanoTime()
            trip()
            lat[i] = System.nanoTime() - t
        }
        report(arm, lat, cpuNs() - c0, ctl(host, port) - s0)
        stream.send.closeWrite()
    }.getOrElse { error("quic client: $it") }
}
