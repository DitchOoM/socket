@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.udp.proof

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos

/** A socket the proof runs a machine over: the link, and the address it holds (the one asked for, or the one the system gave). */
internal class Endpoint(
    val link: DatagramLink,
    val local: PeerKey,
)

/**
 * The network a proof body runs on: the same body runs over the virtual net on a manual clock and over real loopback sockets
 * on the real one. [endpoint] makes a socket (the virtual net holds the address asked for; real loopback binds an address of
 * its own, which [Endpoint.local] says), and [run] drives the hosts until [done] holds, waiting on what the sockets say and
 * on the time the machines asked for, never on a sleep.
 */
internal interface ProofNetwork {
    /** The address a socket on host [number] (1, 2, ...) asks for: a real network ignores it and binds loopback. */
    fun endpoint(wanted: PeerKey): Endpoint

    /** The memory the hosts on this network get: native where the network's engine needs it. */
    val factory: BufferFactory

    /** Now, in nanoseconds on this network's clock. */
    val now: Nanos

    /** Drives [hosts] until [done], and answers whether it was reached before nothing was left to do. */
    fun run(
        hosts: List<DatagramHost>,
        done: () -> Boolean,
    ): Boolean

    fun close()
}

/** The virtual net: a manual clock, a latency, and a rule that loses datagrams. */
internal class VirtualProofNetwork(
    latencyMillis: Long = 0,
    private val limitMillis: Long = 600_000,
) : ProofNetwork {
    val net = VirtualDatagramNet(BufferFactory.Default, latencyNanos = latencyMillis * MS)

    override val factory: BufferFactory = BufferFactory.Default

    override fun endpoint(wanted: PeerKey): Endpoint = Endpoint(net.link(wanted), wanted)

    override val now: Nanos get() = net.now

    override fun run(
        hosts: List<DatagramHost>,
        done: () -> Boolean,
    ): Boolean {
        var guard = 0
        while (guard++ < 100_000) {
            var wake = net.nextDelivery()
            // Turn every host until a whole pass moves nothing: what one sends is what another reads in the same instant.
            var moved = true
            var passes = 0
            while (moved && passes++ < 100) {
                val before = net.takenCount
                for (host in hosts) wake = wake.earlier(host.turn(net.now))
                moved = net.takenCount != before
            }
            if (done()) return true
            wake = wake.earlier(net.nextDelivery())
            if (wake.isIdle) return done()
            val at = wake.fold({ net.now }, { it })
            if (at.raw > limitMillis * MS) return done()
            net.advanceTo(if (at.raw < net.now.raw) net.now else at)
        }
        error("the virtual network did not settle")
    }

    override fun close() = net.close()
}
