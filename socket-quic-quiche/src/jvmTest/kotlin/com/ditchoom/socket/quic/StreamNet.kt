package com.ditchoom.socket.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.quic.QuicStreamReceiver
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.End
import com.ditchoom.socket.quic.core.sched.HandlerHome
import com.ditchoom.socket.quic.core.sched.clientHandlerHome
import com.ditchoom.socket.quic.core.sched.serverHandlerHome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.LongAdder
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Measurement only: StreamAb over a real link, its two ends in two processes. */
object StreamNet {
    /** proto.callers: default, limN (Default limited to N threads), lane (openStream{} block: the connection's handler lane). */
    private val callers = System.getProperty("proto.callers") ?: "default"
    private val disp = callers == "disp"
    private val recv = callers == "recv"
    private val serverRecv = System.getProperty("proto.srecv") == "1"

    /** disp: the block, including the open, runs on the connection's own thread. */
    private suspend fun <R> st(c: QuicConnection, f: suspend (QuicStream) -> R): R =
        if (disp) withContext(c.dispatcher) { f(c.openStream().getOrElse { error("$it") }) } else f(c.openStream().getOrElse { error("$it") })

    private val serverPid = System.getProperty("proto.serverpid")?.toLong() ?: -1L

    /** Context switches so far of this process and of the server's: a proxy for thread wake-ups. */
    private fun csw(pid: Long): Long =
        if (pid < 0) 0L else ProcessBuilder("top", "-l", "1", "-pid", "$pid", "-stats", "csw").redirectErrorStream(true).start().let { pr ->
            val out = pr.inputStream.bufferedReader().readText(); pr.waitFor()
            out.trim().lines().last().trim().toLongOrNull() ?: 0L
        }

    private fun cswBoth(): LongArray = longArrayOf(csw(ProcessHandle.current().pid()), csw(serverPid))

    private val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
    private val mx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private val read = ReadPolicy.Bounded(1.minutes)
    private val write = WritePolicy.Bounded(1.minutes)

    private fun filled(n: Int, first: Byte): PlatformBuffer =
        BufferFactory.Default.allocate(n).apply { writeByte(first); repeat(n - 1) { writeByte(7) }; resetForRead() }

    private fun options(server: Boolean) =
        QuicOptions(
            applicationProtocols = listOf(ApplicationProtocol("bench")),
            verifyPeer = false,
            idleTimeout = IdleTimeout.After(5.minutes),
            flowControl = FlowControl(initialMaxData = 64L shl 20, initialMaxStreamDataBidiRemote = 16L shl 20, initialMaxStreamDataBidiLocal = 16L shl 20),
            incomingStreams = if (server) IncomingStreams.Accept(bidirectional = QuicStreamLimit(5_000u)) else IncomingStreams.Refuse,
        )

    /** server <bind> <port> <cert> <key>, or client <host> <port> <cell> [quick]. */
    @JvmStatic
    fun main(a: Array<String>) {
        System.err.println("backend=" + Class.forName("com.ditchoom.socket.quic.QuicheApiLoaderKt").protectionDomain.codeSource.location)
        if (System.getProperty("proto.server") == "loop") serverHandlerHome(HandlerHome.ConnectionLoop)
        if (System.getProperty("proto.client") == "loop") clientHandlerHome(HandlerHome.ConnectionLoop)
        runBlocking(Dispatchers.Default) {
            if (a[0] == "server") {
                serveQuic(QuicTlsConfig(certChainPath = a[3], privKeyPath = a[4]), options(true), port = a[2].toInt(), host = a[1]) { listener ->
                    println("READY ${listener.port}")
                    listener.handleConnections { c -> c.handleStreams { if (serverRecv) serveRecv(it as QuicStream) else serve(it as QuicStream) } }
                }.getOrElse { error("$it") }
            } else {
                val quick = a.size > 4
                val rounds = if (quick) 1 else Integer.getInteger("rounds", 5)
                val c = connect(a[1], a[2].toInt())
                when (a[3]) {
                    "rr" -> rr(c, rounds, quick)
                    "perreq" -> perRequest(c, rounds, quick)
                    "many" -> many(c, rounds, quick)
                    else -> a[3].removePrefix("bulk").toInt().let { n ->
                        repeat(if (quick) 1 else 3) { bulk(c, n, false, quick) }
                        repeat(rounds) { bulk(c, n, true, quick) }
                    }
                }
                System.out.flush()
                Runtime.getRuntime().halt(0)
            }
        }
    }

    /** The Studio may still be stopping its model servers: up to 40 minutes. */
    private suspend fun connect(host: String, port: Int): QuicConnection {
        var why: Any = ""
        val end = System.nanoTime() + 40.minutes.inWholeNanoseconds
        while (System.nanoTime() < end) {
            return connectQuic(host, port, options(false), timeout = 10.seconds).getOrElse { why = it; null } ?: continue
        }
        error("$why")
    }

    /** The server process's CPU time, asked on a stream of its own. */
    private suspend fun peerCpu(c: QuicConnection): Long {
        val (send, receive) = c.openStream().getOrElse { error("$it") }
        send.seam.write(filled(1, 3), policy = write)
        send.finish()
        val got = BufferFactory.Default.allocate(64)
        while (receive.seam.read(read) { got.write(it) }.fold({ true }, { false })) Unit
        got.resetForRead()
        return got.readLong()
    }

    /** First byte 1: echo each read. Otherwise: drain to FIN, then FIN. */
    private suspend fun serve(stream: QuicStream) {
        val (send, receive) = stream
        val reply = BufferFactory.Default.allocate(64 * 1024)
        var echo = true
        var first = true
        var cpu = false
        while (true) {
            val more =
                receive.seam.read(read) {
                    if (first) { first = false; echo = it.get(it.position()) == 1.toByte(); cpu = it.get(it.position()) == 3.toByte() }
                    if (echo) { reply.resetForWrite(); reply.write(it) } else it.position(it.limit())
                }.fold({ true }, { false })
            if (!more) break
            if (echo) { reply.resetForRead(); send.seam.write(reply, policy = write) }
        }
        if (cpu) { reply.resetForWrite(); reply.writeLong(os.processCpuTime); reply.resetForRead(); send.seam.write(reply, policy = write) }
        send.finish()
    }

    /** The server stream as a receiver: first byte 1 echoes, 3 answers the process cpu at the end, else drains; FIN answers FIN. */
    private class ServeReceiver(val stream: QuicStream) : QuicStreamReceiver {
        val done = CompletableDeferred<Unit>()
        private var first = true
        private var echo = true
        private var cpu = false
        override fun onBytes(bytes: ReadBuffer) {
            if (first) { first = false; echo = bytes.get(bytes.position()) == 1.toByte(); cpu = bytes.get(bytes.position()) == 3.toByte() }
            if (echo) {
                if (stream.send.trySend(bytes).fold({ true }, { false })) bytes.position(bytes.limit())
            } else bytes.position(bytes.limit())
        }
        override fun onEnd(end: End) {
            if (cpu) {
                val r = BufferFactory.Default.allocate(64); r.writeLong(os.processCpuTime); r.resetForRead()
                stream.send.trySend(r)
            }
            stream.send.tryFinish()
            done.complete(Unit)
        }
    }

    private suspend fun serveRecv(stream: QuicStream) {
        val r = ServeReceiver(stream)
        stream.receive.receive(r)
        r.done.await()
    }

    /** Client side: sends a 64 B ping on a stream and again when its echo is whole, recording each trip; ends after [total] trips (or never, [total] < 0). */
    private class Ping(val stream: QuicStream, val total: Int, val lat: LongArray?, val ops: LongAdder?) : QuicStreamReceiver {
        val done = CompletableDeferred<Unit>()
        private val m = filled(64, 1)
        private var got = 0
        private var n = 0
        private var t0 = 0L
        fun ping() { m.position(0); m.setLimit(64); t0 = System.nanoTime(); stream.send.trySend(m) }
        override fun onBytes(bytes: ReadBuffer) {
            got += bytes.remaining(); bytes.position(bytes.limit())
            while (got >= 64) {
                got -= 64
                lat?.let { it[n] = System.nanoTime() - t0 }
                ops?.increment()
                n++
                if (total in 0..n) { done.complete(Unit); return }
                ping()
            }
        }
        override fun onEnd(end: End) { done.complete(Unit) }
    }

    private suspend fun QuicStream.trip(m: PlatformBuffer) {
        m.position(0)
        m.setLimit(64)
        send.seam.write(m, policy = write)
        var got = 0
        while (got < 64) receive.seam.read(read) { got += it.remaining(); it.position(it.limit()) }.fold({ }, { error("ended $it") })
    }

    private suspend fun bulk(c: QuicConnection, n: Int, say: Boolean, quick: Boolean) {
        val mib = if (quick) 64 else 512
        val w0 = cswBoth(); val p0 = peerCpu(c); val c0 = os.processCpuTime; val a0 = mx.totalThreadAllocatedBytes; val t0 = System.nanoTime()
        coroutineScope {
            List(n) {
                async {
                    st(c) { (send, receive) ->
                    val chunk = filled(64 * 1024, 2)
                    repeat(mib * 16 / n) { chunk.position(0); chunk.setLimit(64 * 1024); send.seam.write(chunk, policy = write) }
                    send.finish()
                    while (receive.seam.read(read) { it.position(it.limit()) }.fold({ true }, { false })) Unit
                    }
                }
            }.awaitAll()
        }
        val ns = System.nanoTime() - t0
        val cpu = os.processCpuTime - c0; val al = mx.totalThreadAllocatedBytes - a0; val peer = peerCpu(c) - p0; val w1 = cswBoth()
        if (say) println("bulk$n\trate=%.1f\tcpu=%.3f\tpeercpu=%.3f\tB=%.0f\tcsw=%.2f\tscsw=%.2f".format(mib / (ns / 1e9), cpu / 1e6 / mib, peer / 1e6 / mib, al.toDouble() / mib, (w1[0]-w0[0]).toDouble() / mib.toDouble(), (w1[1]-w0[1]).toDouble() / mib.toDouble()))
    }

    private suspend fun rr(c: QuicConnection, rounds: Int, quick: Boolean) {
        if (recv) return rrRecv(c, rounds, quick)
        st(c) { s -> rr0(c, s, rounds, quick) }
    }

    private suspend fun pingRun(c: QuicConnection, trips: Int, lat: LongArray?) {
        val s = c.openStream().getOrElse { error("$it") }
        val p = Ping(s, trips, lat, null)
        s.receive.receive(p)
        p.ping()
        p.done.await()
        s.send.tryFinish()
    }

    private suspend fun rrRecv(c: QuicConnection, rounds: Int, quick: Boolean) {
        val trips = if (quick) 2_000 else 30_000
        pingRun(c, trips, null)
        val lat = LongArray(trips)
        repeat(rounds) {
            val w0 = cswBoth(); val p0 = peerCpu(c); val c0 = os.processCpuTime; val a0 = mx.totalThreadAllocatedBytes
            pingRun(c, trips, lat)
            val al = mx.totalThreadAllocatedBytes - a0; val cpu = os.processCpuTime - c0; val peer = peerCpu(c) - p0; val w1 = cswBoth()
            lat.sort()
            println("rr\tp50us=%.1f\tp99us=%.1f\tcpu=%.2f\tpeercpu=%.2f\tB=%.0f\tcsw=%.2f\tscsw=%.2f".format(lat[trips / 2] / 1e3, lat[trips * 99 / 100] / 1e3, cpu / 1e3 / trips, peer / 1e3 / trips, al.toDouble() / trips, (w1[0]-w0[0]).toDouble() / trips.toDouble(), (w1[1]-w0[1]).toDouble() / trips.toDouble()))
        }
    }

    /** One request on its own stream, answered by a receiver: the stream's end is the answer's end. */
    private class OneShot(val stream: QuicStream) : QuicStreamReceiver {
        val done = CompletableDeferred<Unit>()
        private val m = filled(64, 1)
        private var got = 0
        fun go() { m.position(0); m.setLimit(64); stream.send.trySend(m) }
        override fun onBytes(bytes: ReadBuffer) {
            got += bytes.remaining(); bytes.position(bytes.limit())
            if (got >= 64) { got = Int.MIN_VALUE; stream.send.tryFinish() }
        }
        override fun onEnd(end: End) { done.complete(Unit) }
    }

    private suspend fun rr0(c: QuicConnection, s: QuicStream, rounds: Int, quick: Boolean) {
        val m = filled(64, 1)
        val trips = if (quick) 2_000 else 30_000
        repeat(trips) { s.trip(m) }
        val lat = LongArray(trips)
        repeat(rounds) {
            val w0 = cswBoth(); val p0 = peerCpu(c); val c0 = os.processCpuTime; val a0 = mx.totalThreadAllocatedBytes
            for (i in 0 until trips) { val t = System.nanoTime(); s.trip(m); lat[i] = System.nanoTime() - t }
            val al = mx.totalThreadAllocatedBytes - a0; val cpu = os.processCpuTime - c0; val peer = peerCpu(c) - p0; val w1 = cswBoth()
            lat.sort()
            println("rr\tp50us=%.1f\tp99us=%.1f\tcpu=%.2f\tpeercpu=%.2f\tB=%.0f\tcsw=%.2f\tscsw=%.2f".format(lat[trips / 2] / 1e3, lat[trips * 99 / 100] / 1e3, cpu / 1e3 / trips, peer / 1e3 / trips, al.toDouble() / trips, (w1[0]-w0[0]).toDouble() / trips.toDouble(), (w1[1]-w0[1]).toDouble() / trips.toDouble()))
        }
    }

    private suspend fun perRequest(c: QuicConnection, rounds: Int, quick: Boolean) {
        val m = filled(64, 1)
        val trips = if (quick) 2_000 else 20_000
        val lat = LongArray(trips)
        repeat(rounds + 1) { round ->
            val w0 = cswBoth(); val p0 = peerCpu(c); val c0 = os.processCpuTime; val a0 = mx.totalThreadAllocatedBytes
            for (i in 0 until trips) {
                val t = System.nanoTime()
                if (recv) {
                    val s = c.openStream().getOrElse { error("$it") }
                    val o = OneShot(s)
                    s.receive.receive(o)
                    o.go()
                    o.done.await()
                } else {
                st(c) { s ->
                s.trip(m)
                s.send.finish()
                while (s.receive.seam.read(read) { it.position(it.limit()) }.fold({ true }, { false })) Unit
                }
                }
                lat[i] = System.nanoTime() - t
            }
            val al = mx.totalThreadAllocatedBytes - a0; val cpu = os.processCpuTime - c0; val peer = peerCpu(c) - p0; val w1 = cswBoth()
            lat.sort()
            if (round > 0) println("perreq\tp50us=%.1f\tp99us=%.1f\tcpu=%.2f\tpeercpu=%.2f\tB=%.0f\tcsw=%.2f\tscsw=%.2f".format(lat[trips / 2] / 1e3, lat[trips * 99 / 100] / 1e3, cpu / 1e3 / trips, peer / 1e3 / trips, al.toDouble() / trips, (w1[0]-w0[0]).toDouble() / trips.toDouble(), (w1[1]-w0[1]).toDouble() / trips.toDouble()))
        }
    }

    /** 1000 open streams, each trading 64 bytes without a pause. */
    private suspend fun many(c: QuicConnection, rounds: Int, quick: Boolean) =
        coroutineScope {
            val ops = LongAdder()
            val work = launch {
                repeat(1000) {
                    launch {
                        if (recv) {
                            val s = c.openStream().getOrElse { error("$it") }
                            val p = Ping(s, -1, null, ops)
                            s.receive.receive(p)
                            p.ping()
                            p.done.await()
                        } else st(c) { s -> val m = filled(64, 1); while (true) { s.trip(m); ops.increment() } }
                    }
                }
            }
            delay(if (quick) 2000 else 6000)
            repeat(rounds) {
                val w0 = cswBoth(); val p0 = peerCpu(c); val o0 = ops.sum(); val c0 = os.processCpuTime; val a0 = mx.totalThreadAllocatedBytes; val t0 = System.nanoTime()
                delay(if (quick) 1000 else 3000)
                val n = (ops.sum() - o0).toDouble()
                val ns = System.nanoTime() - t0; val cpu = os.processCpuTime - c0; val al = mx.totalThreadAllocatedBytes - a0; val peer = peerCpu(c) - p0; val w1 = cswBoth()
                println("many\trate=%.0f\tcpu=%.2f\tpeercpu=%.2f\tB=%.0f\tcsw=%.2f\tscsw=%.2f".format(n * 1e9 / ns, cpu / 1e3 / n, peer / 1e3 / n, al / n, (w1[0]-w0[0]).toDouble() / n, (w1[1]-w0[1]).toDouble() / n))
            }
            System.out.flush()
            Runtime.getRuntime().halt(0)
        }
}
