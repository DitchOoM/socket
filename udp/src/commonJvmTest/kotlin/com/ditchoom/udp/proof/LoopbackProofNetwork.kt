@file:OptIn(
    InternalIoApi::class,
    ExperimentalSansIoApi::class,
    InternalDatagramLoopApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)

package com.ditchoom.udp.proof

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.JdkDatagramEngine
import com.ditchoom.udp.loopback4
import com.ditchoom.udp.openOn
import com.ditchoom.udp.selectableOf
import com.ditchoom.udp.specOf
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import kotlin.test.fail

/**
 * Real loopback sockets from the JDK engine, on the real clock: the machines' own times are what the select waits for, and
 * with none asked for it waits on the sockets alone. [boundMillis] is only the longest a wait may be before the test is failed
 * for hanging; no test depends on reaching it.
 */
internal class LoopbackProofNetwork(
    private val boundMillis: Long = 30_000,
) : ProofNetwork {
    private val engine = JdkDatagramEngine()

    override val factory: BufferFactory = BufferFactory.Default
    private val selector: Selector = Selector.open()
    private val keys = ArrayList<SelectionKey>()
    private val links = ArrayList<com.ditchoom.io.datagram.DatagramLink>()
    private val start = System.nanoTime()

    override fun endpoint(wanted: PeerKey): Endpoint {
        val opened = openOn(engine, specOf(loopback4()))
        val waits = opened.link.waits as? LinkWaits.Channel ?: fail("the engine's link does not wait on a channel")
        keys += selectableOf(waits.channel).register(selector, SelectionKey.OP_READ)
        links += opened.link
        return Endpoint(opened.link, opened.local)
    }

    override val now: Nanos get() = Nanos(System.nanoTime() - start)

    override fun run(
        hosts: List<DatagramHost>,
        done: () -> Boolean,
    ): Boolean {
        val deadline = System.nanoTime() + boundMillis * MS
        while (true) {
            var wake = com.ditchoom.io.datagram.DatagramWake.Idle
            for (host in hosts) wake = wake.earlier(host.turn(now))
            if (done()) return true
            val awaitingRoom = hosts.any { it.awaitingRoom }
            for (key in keys) key.interestOps(if (awaitingRoom) SelectionKey.OP_READ or SelectionKey.OP_WRITE else SelectionKey.OP_READ)
            val untilWake = wake.fold({ boundMillis }, { maxOf(1L, (it.raw - now.raw) / MS + 1) })
            selector.select(minOf(untilWake, boundMillis))
            selector.selectedKeys().clear()
            if (System.nanoTime() > deadline) return done()
        }
    }

    override fun close() {
        links.forEach { it.close() }
        selector.close()
    }
}

internal class LoopbackStunIceTests : StunIceContract() {
    override fun network(): ProofNetwork = LoopbackProofNetwork()
}
