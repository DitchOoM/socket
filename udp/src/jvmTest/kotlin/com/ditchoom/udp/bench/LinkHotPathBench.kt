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
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.udp.DatagramEngine
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.JdkDatagramEngine
import com.ditchoom.udp.LinkRig
import com.ditchoom.udp.QnetDatagramEngine
import com.ditchoom.udp.UdpBatching
import com.ditchoom.udp.loopback4
import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.qnetCallsOfThisRuntime
import com.ditchoom.udp.openOn
import com.ditchoom.udp.specOf
import java.lang.management.ManagementFactory

/**
 * What one datagram costs a link, sent and received on loopback in batches of [BATCH]: the thread's CPU time and what it allocated. Run it from
 * two trees in turn (the same file compiles in both) and compare the rounds; a machine that does other work spreads them. Not a gate.
 *
 * `java -cp <udp's jvmTest classpath> com.ditchoom.udp.bench.LinkHotPathBenchKt <label> <jdk|qnet> <rounds>`
 */
fun main(args: Array<String>) {
    val (label, engineName, rounds) = args
    val engine: DatagramEngine =
        if (engineName == "jdk") JdkDatagramEngine() else QnetDatagramEngine(qnetCallsOfThisRuntime(), BufferFactory.deterministic())
    val a = LinkRig(openOn(engine, specOf(loopback4(), batching = UdpBatching.Newest)), slots = BATCH)
    val b = LinkRig(openOn(engine, specOf(loopback4(), batching = UdpBatching.Newest)), slots = BATCH)
    val payload = BufferFactory.deterministic().allocate(PAYLOAD.bytes)
    repeat(PAYLOAD) { payload.writeByte(it.toByte()) }
    payload.resetForRead()
    val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    fun pass() {
        for (i in 0 until BATCH) {
            payload.position(0)
            a.outbox.put(b.local, PeerKey.Unknown, payload)
        }
        var heard = 0
        while (heard < BATCH) {
            if (a.outbox.count > 0) a.outbox.consume((a.link.send(a.outbox) as SendResult.Took).count)
            when (val r = b.link.receive(b.inbox)) {
                is ReceiveResult.Got -> heard += r.count
                is ReceiveResult.Backlog -> heard += r.count
                else -> Unit
            }
            b.inbox.release()
        }
    }
    repeat(WARM_UP) { pass() }
    repeat(rounds.toInt()) {
        val cpu = threads.currentThreadCpuTime
        val bytes = threads.currentThreadAllocatedBytes
        repeat(PASSES) { pass() }
        val datagrams = PASSES.toLong() * BATCH
        val spent = threads.currentThreadCpuTime - cpu
        val made = threads.currentThreadAllocatedBytes - bytes
        println("HOT $label $engineName ns=${spent / datagrams} bytes=${made.toDouble() / datagrams}")
    }
    a.close()
    b.close()
}

private const val BATCH = 32
private const val PAYLOAD = 1200
private const val WARM_UP = 4_000
private const val PASSES = 4_000
