@file:OptIn(InternalIoApi::class, EngineApi::class)

package com.ditchoom.benchmark

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindTo
import com.ditchoom.address.LocalPort
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.EngineApi
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.bindTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.util.concurrent.atomic.LongAdder
import kotlin.concurrent.thread

/** What this file's connections and servers belong to: nothing ends it, each leaves it when it ends. */
private val tcpOwner = ConnectionScope(CoroutineScope(SupervisorJob()))

/**
 * Many connections echoing 64 bytes against this library's server: the server under test is `TcpListener.bind`'s
 * listener; the load comes from plain NIO client threads that cost the server nothing. Prints throughput, process CPU
 * per operation minus the load generator's, and threads.
 *
 * `-Dconns=1024 -Dsecs=4 -Ddispatcher=io|default`: where the echo coroutines run.
 */
@OptIn(InternalSocketApi::class)
object ManyConnectionEcho {
    @JvmStatic
    fun main(args: Array<String>) {
        val conns = System.getProperty("conns", "1024").toInt()
        val secs = System.getProperty("secs", "4").toLong()
        val dispatcher =
            when (System.getProperty("dispatcher", "io")) {
                "default" -> Dispatchers.Default
                else -> Dispatchers.IO
            }
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val server: TcpListener =
            runBlocking {
                tcpOwner
                    .bindTcp(
                        BindTo.loopback(LocalPort.Ephemeral),
                        ServerTls.Plaintext,
                        backlog = (Backlog.AtMost.of(4096) as Backlog.AtMost.Made.Ok).backlog,
                    ).orReturn { error("not bound: $it") }
            }
        scope.launch {
            server.serve {
                val peer = this
                while (true) {
                    peer
                        .read(
                            Deadline.UntilClosed,
                        ) { peer.write(unguarded(), Deadline.UntilClosed).orReturn { error("write failed: $it") } }
                        .fold({ }, { break })
                }
            }
        }
        val port = server.port.number
        val count = LongAdder()
        val gens = minOf(4, conns)
        val loadThreads =
            List(gens) { g ->
                thread(name = "cli-$g", isDaemon = true) { drive(port, conns / gens, count) }
            }
        Thread.sleep(3000)
        val tmx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean

        fun loadGenCpu() =
            loadThreads.sumOf { t ->
                tmx.allThreadIds.firstOrNull { id -> tmx.getThreadInfo(id)?.threadName == t.name }?.let { tmx.getThreadCpuTime(it) }
                    ?: 0L
            }
        val c0 = count.sum()
        val cpu0 = os.processCpuTime
        val gen0 = loadGenCpu()
        val t0 = System.nanoTime()
        Thread.sleep(secs * 1000)
        val ops = count.sum() - c0
        val wall = System.nanoTime() - t0
        val cpu = os.processCpuTime - cpu0
        val gen = loadGenCpu() - gen0
        println(
            "MANY dispatcher=${System.getProperty(
                "dispatcher",
                "io",
            )} conns=$conns ops_per_s=%.0f server_cpu_us_per_op=%.1f total_cpu_us_per_op=%.1f threads=%d"
                .format(ops * 1e9 / wall, (cpu - gen) / 1e3 / ops, cpu / 1e3 / ops, Thread.activeCount()),
        )
        println("TOTALOPS ${count.sum()}")
        runBlocking { server.stopAccepting() }
        scope.cancel()
        System.exit(0)
    }

    /** One selector thread driving [n] connections: write 64 bytes, wait for the 64-byte echo, repeat. */
    private fun drive(
        port: Int,
        n: Int,
        count: LongAdder,
    ) {
        val selector = Selector.open()
        val msg = ByteBuffer.allocateDirect(64).also { b -> repeat(64) { b.put('r'.code.toByte()) } }
        repeat(n) {
            val ch = SocketChannel.open(InetSocketAddress("127.0.0.1", port))
            ch.socket().tcpNoDelay = true
            ch.configureBlocking(false)
            ch.register(selector, SelectionKey.OP_READ, ByteBuffer.allocateDirect(64))
            msg.clear()
            ch.write(msg)
        }
        while (true) {
            selector.select()
            val keys = selector.selectedKeys().iterator()
            while (keys.hasNext()) {
                val key = keys.next()
                keys.remove()
                val ch = key.channel() as SocketChannel
                val buf = key.attachment() as ByteBuffer
                val read = ch.read(buf)
                if (read < 0) {
                    key.cancel()
                    continue
                }
                if (!buf.hasRemaining()) {
                    buf.clear()
                    count.increment()
                    msg.clear()
                    ch.write(msg)
                }
            }
        }
    }
}
