@file:OptIn(
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    InternalSocketApi::class,
    InternalQnetApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.udp.bench

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.udp.DatagramEngine
import com.ditchoom.udp.DatagramLoop
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.JdkDatagramEngine
import com.ditchoom.udp.LinkRig
import com.ditchoom.udp.LoopsOptions
import com.ditchoom.udp.QnetDatagramEngine
import com.ditchoom.udp.SharedLinkLoops
import com.ditchoom.udp.UdpBatching
import com.ditchoom.udp.loopback4
import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.qnetCallsOfThisRuntime
import com.ditchoom.udp.openOn
import com.ditchoom.udp.specOf
import java.lang.management.ManagementFactory
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/** Sends each datagram's first byte back; makes nothing per datagram. */
private class PlainEcho : DatagramMachine {
    private val to = Array(HELD) { PeerKey.Unknown }
    private val from = Array(HELD) { PeerKey.Unknown }
    private val said = ByteArray(HELD)
    private var head = 0
    private var held = 0

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) {
        if (held == HELD) return
        val at = (head + held++) % HELD
        to[at] = d.from
        from[at] = d.on
        said[at] = d.payload.get(d.payload.position())
    }

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    ) = Unit

    override fun onReady(
        peer: PeerKey,
        on: PeerKey,
        info: LinkInfo,
        now: Nanos,
    ) = Unit

    override fun onCut(
        from: PeerKey,
        on: PeerKey,
        now: Nanos,
    ) = Unit

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal.LinkRefusal,
        now: Nanos,
    ) = Unit

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        while (held > 0) {
            val room = out.buffer(from[head])
            if (room.remaining() == 0) break
            room.writeByte(said[head])
            if (out.cut(to[head]) == Put.Full) break
            head = (head + 1) % HELD
            held--
        }
        return DatagramWake.Idle
    }

    private companion object {
        const val HELD = 64
    }
}

private fun <T> DatagramLoop.ask(read: (DatagramHost) -> T): T {
    val answer = CompletableFuture<T>()
    post { host, _ -> answer.complete(read(host)) }
    return answer.get(60, TimeUnit.SECONDS)
}

/**
 * Many machines, each with a socket of its own, on some loops: what they hold while they wait, and what one datagram costs the loop with that
 * many machines waiting beside the busy one. As many loops as machines is a thread each, as every session had before. Not a gate.
 *
 * `java -cp <udp's jvmTest classpath> com.ditchoom.udp.bench.SharedLoopBenchKt <jdk|qnet> <machines> <loops> <rounds>`
 */
fun main(args: Array<String>) {
    val engine: DatagramEngine =
        if (args[0] == "jdk") JdkDatagramEngine() else QnetDatagramEngine(qnetCallsOfThisRuntime(), BufferFactory.deterministic())
    val machines = args[1].toInt()
    val rounds = args[3].toInt()
    val mx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    // One socket first, so that what the libraries load once is not counted as the machines'.
    LinkRig(openOn(engine, specOf(loopback4(), batching = UdpBatching.Newest))).close()
    val heapBefore = heapKiB()
    val before = residentKiB()
    val threadsBefore = mx.threadCount
    val loops =
        SharedLinkLoops(
            engine,
            TransportConfig.Default.clocks.monotonic,
            BufferFactory.deterministic(),
            LoopsOptions.Default.withThreads(args[2].toInt()),
        )
    val hosted = List(machines) { loops.host(PlainEcho()) }
    val ends =
        hosted.map { loop ->
            loop.ask { host ->
                val opened = openOn(engine, specOf(loopback4(), batching = UdpBatching.Newest))
                host.add(opened.local, opened.link)
                opened.local
            }
        }
    val heap = heapKiB() - heapBefore
    println(
        "IDLE ${args[0]} machines=$machines loops=${loops.running} threads=${mx.threadCount - threadsBefore} " +
            "heapKiB=$heap residentKiB=${residentKiB() - before}",
    )
    val loopThread = hosted.last().ask { currentThreadId() }
    val client = LinkRig(openOn(engine, specOf(loopback4(), batching = UdpBatching.Newest)), slots = BATCH, slotBytes = 64)
    val byte = BufferFactory.deterministic().allocate(1.bytes).also { it.writeByte(1) }
    byte.resetForRead()

    fun exchange() {
        for (i in 0 until BATCH) {
            byte.position(0)
            client.outbox.put(ends.last(), PeerKey.Unknown, byte)
        }
        var heard = 0
        while (heard < BATCH) {
            if (client.outbox.count > 0) client.outbox.consume((client.link.send(client.outbox) as SendResult.Took).count)
            when (val r = client.link.receive(client.inbox)) {
                is ReceiveResult.Got -> heard += r.count
                is ReceiveResult.Backlog -> heard += r.count
                ReceiveResult.Empty -> client.awaitReadable()
                else -> error("$r")
            }
            client.inbox.release()
        }
    }
    repeat(WARM_UP) { exchange() }
    repeat(rounds) {
        val cpu = mx.getThreadCpuTime(loopThread)
        val made = mx.getThreadAllocatedBytes(loopThread)
        repeat(PASSES) { exchange() }
        val datagrams = PASSES.toLong() * BATCH
        println(
            "ECHO ${args[0]} machines=$machines loops=${loops.running} ns=${(mx.getThreadCpuTime(loopThread) - cpu) / datagrams} " +
                "bytes=${(mx.getThreadAllocatedBytes(loopThread) - made).toDouble() / datagrams}",
        )
    }
    exitProcess(0)
}

@Suppress("DEPRECATION")
private fun currentThreadId(): Long = Thread.currentThread().id

private fun heapKiB(): Long {
    repeat(3) { System.gc() }
    return ManagementFactory.getMemoryMXBean().heapMemoryUsage.used / 1024
}

private fun residentKiB(): Long =
    ProcessBuilder("ps", "-o", "rss=", "-p", ProcessHandle.current().pid().toString())
        .start()
        .inputStream
        .bufferedReader()
        .readText()
        .trim()
        .toLong()

private const val BATCH = 16
private const val WARM_UP = 5_000
private const val PASSES = 5_000
